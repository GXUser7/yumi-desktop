//go:build unix

package main

import (
	"errors"
	"flag"
	"fmt"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"sync"
	"syscall"
	"time"

	"github.com/GXUser7/yumi-desktop/service/firewall"
)

const serviceName = "app.yumi.desktop.tunnel"

// The tunnel's own adapter. Linux lets a device carry any name; macOS requires utunN, so the
// tunnel picks the first free unit in utun69..utun89 (starting at utun70 for portable mode) to
// avoid EBUSY collisions with other VPNs or an installed daemon.
func tunAdapterName() string {
	if !isDarwin() {
		if portableMode {
			return "YumiPort"
		}
		return "Yumi"
	}
	ifaces, err := net.Interfaces()
	if err != nil {
		if portableMode {
			return "utun70"
		}
		return "utun69"
	}
	names := make([]string, 0, len(ifaces))
	for _, iface := range ifaces {
		names = append(names, iface.Name)
	}
	return chooseFreeDarwinTun(portableMode, names)
}

func isDarwin() bool { return runtime.GOOS == "darwin" }

// A worker needs no console games on unix; the indirection exists because syscall.SysProcAttr
// differs per platform and the shared supervisor wants one answer.
func childProcAttr() *syscall.SysProcAttr { return nil }

// Where the service keeps what belongs to it: journals, geo databases, the crash snapshot.
// Only the daemon (root) writes here; the app never names a path, it only asks. The override
// exists for the tests and for running the daemon in a sandbox that owns its own tree.
func systemStateDirectory() string {
	if stateDirOverride != "" {
		return stateDirOverride
	}
	if dir := os.Getenv("YUMI_STATE_DIR"); dir != "" {
		return dir
	}
	if isDarwin() {
		return "/Library/Application Support/Yumi Desktop"
	}
	return "/var/lib/yumi-desktop"
}

func dataRoot() string { return systemStateDirectory() }

func geoDirectory() string {
	root := systemStateDirectory()
	if root == "" {
		return ""
	}
	return filepath.Join(root, "geo")
}

// The journal sits in the state directory for the same reason it sits under ProgramData on
// Windows: a program directory that changes under a running install is the kind of thing
// installers and package managers both take badly.
func workerJournal() *os.File {
	return openWorkerJournalAppend(true)
}

func openWorkerJournalAppend(writeHeader bool) *os.File {
	journalMu.Lock()
	defer journalMu.Unlock()
	root := systemStateDirectory()
	if root == "" {
		return nil
	}
	if os.MkdirAll(root, 0o755) != nil {
		return nil
	}
	if dirInfo, err := os.Lstat(root); err != nil || dirInfo.Mode()&os.ModeSymlink != 0 || !dirInfo.IsDir() {
		return nil
	}
	path := filepath.Join(root, "worker.log")
	if info, err := os.Lstat(path); err == nil {
		if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
			return nil
		}
		if info.Size() > 1<<20 {
			_ = os.Rename(path, path+".1")
		}
	}
	file, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_APPEND|syscall.O_NOFOLLOW, 0o644)
	if err != nil {
		return nil
	}
	if writeHeader {
		_, _ = file.WriteString("\n--- " + time.Now().Format(time.RFC3339) + " ---\n")
	}
	return file
}

func openWorkerJournalRead() (*os.File, error) {
	root := systemStateDirectory()
	if root == "" {
		return nil, os.ErrNotExist
	}
	if dirInfo, err := os.Lstat(root); err != nil || dirInfo.Mode()&os.ModeSymlink != 0 || !dirInfo.IsDir() {
		return nil, errors.New("state dir unavailable")
	}
	path := filepath.Join(root, "worker.log")
	info, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return nil, errors.New("journal is not a regular file")
	}
	return os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW, 0)
}

// Only the daemon and the administrators may write what the core parses; on unix that is a
// directory the daemon created as root, which is exactly that.
func secureDirectory(dir string) error {
	if dir == "" {
		return errors.New("empty directory")
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	info, err := os.Lstat(dir)
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return errors.New("directory is not regular")
	}
	return nil
}

/** This process's own account, as a uid in decimal — the unix answer to the owner SID. */
func currentOwner() (string, error) {
	return strconv.Itoa(os.Getuid()), nil
}

func socketPath() string {
	if ipcEndpointOverride != "" {
		return ipcEndpointOverride
	}
	if isDarwin() {
		return "/var/run/yumi/tunnel.sock"
	}
	return "/run/yumi/tunnel.sock"
}

func validatePortableSocketPath(path string) bool {
	if path == "" || !filepath.IsAbs(path) {
		return false
	}
	clean := filepath.Clean(path)
	if clean == "/run/yumi/tunnel.sock" || clean == "/var/run/yumi/tunnel.sock" {
		return false
	}
	return len(clean) <= 103
}

/*
The unix socket stands in for the named pipe. It lives in a root-owned directory, is created
fresh on every start — /run and /var/run are tmpfs on Linux, so yesterday's socket is gone with
the boot — and is handed to the owner, whose uid the peer check below enforces properly.
*/
func listenIPC(owner string) (net.Listener, error) {
	uid, err := strconv.Atoi(owner)
	if err != nil {
		return nil, fmt.Errorf("bad owner uid %q", owner)
	}
	path := socketPath()
	dir := filepath.Dir(path)
	dirPerm := os.FileMode(0o755)
	if portableMode {
		dirPerm = 0o700
	}
	if err := os.MkdirAll(dir, dirPerm); err != nil {
		return nil, err
	}
	if dirInfo, err := os.Lstat(dir); err != nil || dirInfo.Mode()&os.ModeSymlink != 0 || !dirInfo.IsDir() {
		return nil, errors.New("socket directory is not regular")
	}
	if info, err := os.Lstat(path); err == nil {
		if info.Mode()&os.ModeSocket == 0 {
			return nil, errors.New("socket path exists and is not a socket")
		}
		// A socket that answers belongs to a daemon that is already running; taking it away would
		// leave that daemon deaf. Fail loudly instead.
		if conn, err := net.DialTimeout("unix", path, 500*time.Millisecond); err == nil {
			conn.Close()
			return nil, errors.New("another tunnel service is already listening")
		}
		_ = os.Remove(path)
	}
	listener, err := net.Listen("unix", path)
	if err != nil {
		return nil, err
	}
	mode := os.FileMode(0o660)
	if portableMode && proxyMode {
		mode = 0o600
	}
	if err := os.Chmod(path, mode); err != nil {
		listener.Close()
		return nil, err
	}
	if os.Geteuid() == 0 {
		if err := os.Chown(path, uid, -1); err != nil {
			listener.Close()
			return nil, err
		}
	}
	return listener, nil
}

func watchParentProcessUnix(parentPID int) <-chan struct{} {
	ch := make(chan struct{})
	if parentPID <= 0 {
		return ch
	}
	go func() {
		defer close(ch)
		ticker := time.NewTicker(500 * time.Millisecond)
		defer ticker.Stop()
		for {
			if err := syscall.Kill(parentPID, 0); errors.Is(err, syscall.ESRCH) {
				return
			}
			<-ticker.C
		}
	}()
	return ch
}

func closeUnixListener(listener net.Listener, sockPath string) {
	if ul, ok := listener.(*net.UnixListener); ok {
		ul.SetUnlinkOnClose(true)
		_ = ul.Close()
		return
	}
	_ = listener.Close()
	if sockPath != "" {
		_ = os.Remove(sockPath)
	}
}

func unixSocketListening(path string) bool {
	if path == "" {
		return false
	}
	if _, err := os.Lstat(path); err != nil {
		return false
	}
	conn, err := net.DialTimeout("unix", path, 200*time.Millisecond)
	if err != nil {
		return false
	}
	_ = conn.Close()
	return true
}

func runPortableUnix(owner string, parentPID int) error {
	if stateDirOverride == "" {
		return errors.New("portable mode requires --state-dir")
	}
	if !validatePortableSocketPath(ipcEndpointOverride) {
		return errors.New("portable mode requires valid --socket")
	}
	if _, err := strconv.Atoi(owner); err != nil {
		found, err := currentOwner()
		if err != nil {
			return err
		}
		owner = found
	}
	_ = os.Setenv("YUMI_STATE_DIR", stateDirOverride)
	_ = os.Setenv("YUMI_PORTABLE", "1")
	if err := secureDirectory(stateDirOverride); err != nil {
		return err
	}
	listener, err := listenIPC(owner)
	if err != nil {
		return err
	}
	var closeListenerOnce sync.Once
	closeListener := func() {
		closeListenerOnce.Do(func() {
			closeUnixListener(listener, socketPath())
		})
	}
	defer closeListener()
	if proxyMode {
		restoreAbandonedProxy()
	} else {
		if err := firewall.CleanupLeftovers(); err != nil {
			msg := "firewall cleanup failed: " + detailOf(err)
			journalLine(msg)
			fmt.Fprintln(os.Stderr, msg)
		}
		restoreWorkerNetwork()
		restoreAbandonedLocation()
	}
	s := newSupervisor()
	// Close the listening socket BEFORE tearing down the worker/firewall so an incoming daemon
	// restart never collides with "another tunnel service is already listening".
	defer func() {
		closeListener()
		shutdownSupervisor(s)
	}()
	serveUntilClosed(listener, owner, s)
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(signals)
	parentDone := watchParentProcessUnix(parentPID)
	select {
	case <-signals:
	case <-s.shutdownCh:
		time.Sleep(150 * time.Millisecond)
	case <-parentDone:
	}
	return nil
}

/** The one rule: a connection from the owner's uid, and from nobody else. */
func authenticated(conn net.Conn, owner string) bool {
	uid, err := strconv.Atoi(owner)
	if err != nil {
		return false
	}
	peer, ok := peerUID(conn)
	return ok && peer == uid
}

func runDaemon(owner string) error {
	if _, err := strconv.Atoi(owner); err != nil {
		found, err := currentOwner()
		if err != nil {
			return err
		}
		owner = found
	}
	// A previous life of this daemon may have died with the location mode applied and its
	// snapshot still on disk. Before anything else, the machine goes back to how that snapshot
	// found it.
	listener, err := listenIPC(owner)
	if err != nil {
		return err
	}
	var closeListenerOnce sync.Once
	closeListener := func() {
		closeListenerOnce.Do(func() {
			closeUnixListener(listener, socketPath())
		})
	}
	defer closeListener()
	if err := firewall.CleanupLeftovers(); err != nil {
		msg := "firewall cleanup failed: " + detailOf(err)
		journalLine(msg)
		fmt.Fprintln(os.Stderr, msg)
	}
	restoreWorkerNetwork()
	restoreAbandonedLocation()
	s := newSupervisor()
	// Close the listening socket BEFORE tearing down the worker/firewall so an incoming daemon
	// during upgrade/restart never hits "another tunnel service is already listening".
	defer func() {
		closeListener()
		shutdownSupervisor(s)
	}()
	serveUntilClosed(listener, owner, s)
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(signals)
	<-signals
	return nil
}

/*
--install registers the daemon with the machine's own service manager and starts it, the way the
Windows build registers with the service control manager. Both managers get the owner in the
arguments, so the socket belongs to whoever will actually use the tunnel and not to whoever
answered the elevation prompt — the app passes the uid it is running as.
*/
func install(owner string) error {
	if os.Geteuid() != 0 {
		return errors.New("install requires administrator privileges")
	}
	if owner == "" {
		found, err := currentOwner()
		if err != nil {
			return err
		}
		owner = found
	}
	if uid, err := strconv.ParseUint(owner, 10, 32); err != nil || uid > 4294967294 {
		return fmt.Errorf("bad owner uid %q", owner)
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	helper := installedServicePath()
	if err := stageServiceBinary(exe, helper); err != nil {
		return err
	}
	exe = helper
	if isDarwin() {
		return installLaunchd(exe, owner)
	}
	return installSystemd(exe, owner)
}

func installSystemd(exe, owner string) error {
	const unit = "yumi-tunnel.service"
	body := fmt.Sprintf(`[Unit]
Description=Yumi VPN tunnel
Documentation=https://github.com/GXUser7/yumi-desktop
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=%q --service --owner %s
Restart=always
RestartSec=2

[Install]
WantedBy=multi-user.target
`, exe, owner)
	path := "/etc/systemd/system/" + unit
	if err := os.WriteFile(path, []byte(body), 0o644); err != nil {
		return err
	}
	if out, err := runSystemCommand("systemctl", "daemon-reload"); err != nil {
		return fmt.Errorf("daemon-reload: %s", out)
	}
	// A restart covers the update path, where the unit already existed with an old owner in it.
	if out, err := runSystemCommand("systemctl", "restart", unit); err != nil {
		return fmt.Errorf("restart: %s", out)
	}
	if out, err := runSystemCommand("systemctl", "enable", unit); err != nil {
		return fmt.Errorf("enable: %s", out)
	}
	return nil
}

func ensureLaunchdStateDir(dir string) error {
	if err := secureDirectory(dir); err != nil {
		return err
	}
	if os.Geteuid() == 0 {
		if err := os.Chown(dir, 0, 0); err != nil {
			return err
		}
	}
	return os.Chmod(dir, 0o755)
}

func writeLaunchdPlist(path string, body []byte) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	if info, err := os.Lstat(path); err == nil && info.Mode()&os.ModeSymlink != 0 {
		return errors.New("launchd plist path must not be a symlink")
	}
	tmp, err := os.CreateTemp(dir, ".yumi-launchd-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	_, err = tmp.Write(body)
	if err == nil && os.Geteuid() == 0 {
		err = tmp.Chown(0, 0)
	}
	if err == nil {
		err = tmp.Chmod(0o644)
	}
	if err == nil {
		err = tmp.Sync()
	}
	closeErr := tmp.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	if err := os.Rename(tmpName, path); err != nil {
		return err
	}
	if os.Geteuid() == 0 {
		if err := os.Chown(path, 0, 0); err != nil {
			return err
		}
	}
	return os.Chmod(path, 0o644)
}

func installLaunchd(exe, owner string) error {
	plistPath := "/Library/LaunchDaemons/" + serviceName + ".plist"
	return runLaunchdInstall(
		launchdInstallOps{
			ensureStateDir: ensureLaunchdStateDir,
			writePlist:     writeLaunchdPlist,
			run:            runSystemCommand,
			socketActive:   unixSocketListening,
		},
		serviceName,
		plistPath,
		exe,
		owner,
		systemStateDirectory(),
		socketPath(),
	)
}

func removeService() error {
	var err error
	if isDarwin() {
		_, _ = runSystemCommand("launchctl", "bootout", "system/"+serviceName)
		if e := os.Remove("/Library/LaunchDaemons/" + serviceName + ".plist"); e != nil && !errors.Is(e, os.ErrNotExist) {
			err = errors.Join(err, e)
		}
	} else {
		const unit = "yumi-tunnel.service"
		_, _ = runSystemCommand("systemctl", "disable", "--now", unit)
		if e := os.Remove("/etc/systemd/system/" + unit); e != nil && !errors.Is(e, os.ErrNotExist) {
			err = errors.Join(err, e)
		} else {
			_, _ = runSystemCommand("systemctl", "daemon-reload")
		}
	}
	err = errors.Join(err, firewall.CleanupLeftovers())
	restoreWorkerNetwork()
	restoreAbandonedLocation()
	if helper := installedServicePath(); helper != "" {
		if e := os.Remove(helper); e != nil && !errors.Is(e, os.ErrNotExist) {
			err = errors.Join(err, e)
		}
	}
	return err
}

func main() {
	isWorker := flag.Bool("worker", false, "")
	isProbe := flag.Bool("probe", false, "")
	isProbeStream := flag.Bool("probe-stream", false, "")
	isService := flag.Bool("service", false, "")
	isPortable := flag.Bool("portable", false, "")
	isProxy := flag.Bool("proxy", false, "")
	geoUpdateFlag := flag.Bool("geo-update", false, "")
	stateDir := flag.String("state-dir", "", "")
	socketOverride := flag.String("socket", "", "")
	parentPID := flag.Int("parent-pid", 0, "")
	installFlag := flag.Bool("install", false, "")
	removeFlag := flag.Bool("uninstall", false, "")
	printOwner := flag.Bool("print-owner", false, "")
	ownerOut := flag.String("owner-out", "", "")
	owner := flag.String("owner", "", "")
	flag.Parse()
	if *isPortable {
		portableMode = true
	}
	if *isProxy {
		proxyMode = true
	}
	if *stateDir != "" {
		stateDirOverride = *stateDir
	}
	if *socketOverride != "" {
		ipcEndpointOverride = *socketOverride
	}
	var err error
	switch {
	case *isWorker && *isProxy:
		runProxyWorker()
		return
	case *isWorker:
		worker()
		return
	case *isProbe:
		err = runProbeCLI()
	case *isProbeStream:
		err = runProbeStreamCLI()
	case *printOwner || *ownerOut != "":
		id, e := currentOwner()
		if e != nil {
			err = e
			break
		}
		if *ownerOut != "" {
			err = os.WriteFile(*ownerOut, []byte(id), 0o644)
		} else {
			_, err = os.Stdout.WriteString(id)
		}
	case *installFlag:
		err = install(*owner)
	case *removeFlag:
		err = removeService()
	case *isPortable && *geoUpdateFlag:
		if err = runPortableGeoUpdate(nil, geoAssets); err != nil {
			os.Stderr.WriteString(detailOf(err) + "\n")
			os.Exit(1)
		}
		return
	case *isPortable:
		err = runPortableUnix(*owner, *parentPID)
	case *isService:
		err = runDaemon(*owner)
	default:
		os.Exit(2)
	}
	if err != nil {
		fmt.Fprintf(os.Stderr, "Yumi service operation failed: %s\n", detailOf(err))
		os.Exit(1)
	}
}
