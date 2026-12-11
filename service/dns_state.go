package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
)

type dnsServiceState struct {
	Name    string   `json:"name"`
	Servers []string `json:"servers"`
}
type dnsState struct {
	Mode          string            `json:"mode"`
	Interface     string            `json:"interface,omitempty"`
	Original      []byte            `json:"original,omitempty"`
	SymlinkTarget string            `json:"symlinkTarget,omitempty"`
	Services      []dnsServiceState `json:"services,omitempty"`
}
type dnsManager struct {
	directory       string
	resolvPath      string
	run             commandRunner
	interfaceExists func(string) bool
	flush           func()
}

func flushMacDNSCache(run commandRunner) {
	if run == nil {
		return
	}
	_, _ = run("dscacheutil", "-flushcache")
	_, _ = run("killall", "-HUP", "mDNSResponder")
}

func parseMacNetworkServices(text string, includeDisabled bool) []string {
	var services []string
	for index, line := range strings.Split(text, "\n") {
		name := strings.TrimSpace(line)
		if index == 0 || name == "" {
			continue
		}
		if strings.HasPrefix(name, "*") {
			if !includeDisabled {
				continue
			}
			name = strings.TrimSpace(strings.TrimPrefix(name, "*"))
			if name == "" {
				continue
			}
		}
		services = append(services, name)
	}
	return services
}

func isRemovedMacNetworkServiceError(out string, err error) bool {
	msg := strings.ToLower(out)
	if err != nil {
		msg += " " + strings.ToLower(err.Error())
	}
	return strings.Contains(msg, "not a recognized network service")
}

func (m dnsManager) path() string            { return filepath.Join(m.directory, "dns-state.json") }
func (m dnsManager) save(st *dnsState) error { return writeStateFile(m.path(), st) }
func (m dnsManager) load() (*dnsState, error) {
	data, err := os.ReadFile(m.path())
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var st dnsState
	if err := json.Unmarshal(data, &st); err != nil {
		return nil, err
	}
	return &st, nil
}
func (m dnsManager) applyMac() (err error) {
	if err = m.restore(); err != nil {
		return err
	}
	text, err := m.run("networksetup", "-listallnetworkservices")
	if err != nil {
		return err
	}
	services := parseMacNetworkServices(text, false)
	var candidates []dnsServiceState
	var queryErrs error
	for _, name := range services {
		answer, e := m.run("networksetup", "-getdnsservers", name)
		if e != nil {
			fmt.Fprintf(os.Stderr, "dns: skipping %s (-getdnsservers): %v\n", name, e)
			queryErrs = errors.Join(queryErrs, fmt.Errorf("DNS for %s: %w", name, e))
			continue
		}
		servers, e := parseMacDNSServers(answer)
		if e != nil {
			fmt.Fprintf(os.Stderr, "dns: skipping %s: %v\n", name, e)
			queryErrs = errors.Join(queryErrs, fmt.Errorf("DNS for %s: %w", name, e))
			continue
		}
		candidates = append(candidates, dnsServiceState{Name: name, Servers: servers})
	}
	if len(candidates) == 0 {
		if queryErrs != nil {
			return queryErrs
		}
		return errors.New("no active network services")
	}
	st := &dnsState{Mode: "macos", Services: candidates}
	if err = m.save(st); err != nil {
		return err
	}
	macDNS := tunDNSV4ForOS("darwin")
	var applied []dnsServiceState
	var applyErrs error
	for _, service := range candidates {
		if _, e := m.run("networksetup", "-setdnsservers", service.Name, macDNS); e != nil {
			fmt.Fprintf(os.Stderr, "dns: skipping %s (-setdnsservers): %v\n", service.Name, e)
			applyErrs = errors.Join(applyErrs, fmt.Errorf("DNS for %s: %w", service.Name, e))
			continue
		}
		applied = append(applied, service)
	}
	if len(applied) == 0 {
		if removeErr := os.Remove(m.path()); removeErr != nil && !errors.Is(removeErr, os.ErrNotExist) {
			applyErrs = errors.Join(applyErrs, removeErr)
		}
		return applyErrs
	}
	if len(applied) < len(candidates) {
		st.Services = applied
		if saveErr := m.save(st); saveErr != nil {
			return errors.Join(saveErr, m.restore())
		}
	}
	if m.flush != nil {
		m.flush()
	}
	return nil
}
func parseMacDNSServers(text string) ([]string, error) {
	text = strings.TrimSpace(text)
	if text == "" || strings.HasPrefix(text, "There aren't any DNS Servers set on ") {
		return nil, nil
	}
	lower := strings.ToLower(text)
	if strings.HasPrefix(text, "**") || strings.HasPrefix(lower, "networksetup:") {
		return nil, fmt.Errorf("unexpected DNS response %q", text)
	}
	servers := strings.Fields(text)
	valid := 0
	for _, server := range servers {
		if _, err := netip.ParseAddr(server); err == nil {
			valid++
		}
	}
	if valid == len(servers) {
		return servers, nil
	}
	if valid == 0 {
		// On non-English macOS locales, `networksetup -getdnsservers` exits 0 with a localized
		// "There aren't any DNS Servers set on ..." sentence. Treat as Empty (DHCP).
		return nil, nil
	}
	return nil, fmt.Errorf("unexpected DNS response %q", text)
}
func (m dnsManager) applyResolved(tun string) (err error) {
	if err = m.restore(); err != nil {
		return err
	}
	if err = m.save(&dnsState{Mode: "resolved", Interface: tun}); err != nil {
		return err
	}
	defer func() {
		if err != nil {
			err = errors.Join(err, m.restore())
		}
	}()
	for _, args := range [][]string{{"dns", tun, tunDNSV4}, {"domain", tun, "~."}, {"default-route", tun, "true"}} {
		if _, err = m.run("resolvectl", args...); err != nil {
			return err
		}
	}
	return nil
}

func writeFileAtomic(path string, data []byte, mode os.FileMode) error {
	dir := filepath.Dir(path)
	f, err := os.CreateTemp(dir, ".yumi-resolv-*")
	if err != nil {
		return err
	}
	tmp := f.Name()
	defer os.Remove(tmp)
	if _, err = f.Write(data); err == nil {
		err = f.Chmod(mode)
	}
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(tmp, path)
}

func restoreSymlinkAtomic(path, target string) error {
	dir := filepath.Dir(path)
	tmpDir, err := os.MkdirTemp(dir, ".yumi-resolv-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(tmpDir)
	link := filepath.Join(tmpDir, "resolv.conf")
	if err := os.Symlink(target, link); err != nil {
		return err
	}
	return os.Rename(link, path)
}

func (m dnsManager) applyFile() (err error) {
	if err = m.restore(); err != nil {
		return err
	}
	info, err := os.Lstat(m.resolvPath)
	if err != nil {
		return err
	}
	var st *dnsState
	if info.Mode()&os.ModeSymlink != 0 {
		target, err := os.Readlink(m.resolvPath)
		if err != nil {
			return err
		}
		st = &dnsState{Mode: "file", SymlinkTarget: target}
	} else {
		if !info.Mode().IsRegular() {
			return fmt.Errorf("%s is not a regular file", m.resolvPath)
		}
		data, err := os.ReadFile(m.resolvPath)
		if err != nil {
			return err
		}
		st = &dnsState{Mode: "file", Original: data}
	}
	if err = m.save(st); err != nil {
		return err
	}
	if err = writeFileAtomic(m.resolvPath, []byte("# managed by Yumi Desktop\nnameserver "+tunDNSV4+"\n"), 0o644); err != nil {
		return errors.Join(err, m.restore())
	}
	return nil
}

// Recovery is read from disk, including in a replacement supervisor after SIGKILL. Retain every
// failed restoration for another attempt; do not replay successful ones over later user changes.
func (m dnsManager) restore() error {
	st, err := m.load()
	if err != nil {
		return err
	}
	if st == nil {
		return m.restoreLegacyFile()
	}
	switch st.Mode {
	case "macos":
		var existing map[string]bool
		if listText, listErr := m.run("networksetup", "-listallnetworkservices"); listErr == nil {
			names := parseMacNetworkServices(listText, true)
			existing = make(map[string]bool, len(names))
			for _, name := range names {
				existing[name] = true
			}
		}
		var failed []dnsServiceState
		var result error
		restoredAny := false
		for _, service := range st.Services {
			if existing != nil && !existing[service.Name] {
				fmt.Fprintf(os.Stderr, "dns: dropping removed macOS network service %q from restore state\n", service.Name)
				continue
			}
			args := []string{"-setdnsservers", service.Name}
			if len(service.Servers) == 0 {
				args = append(args, "Empty")
			} else {
				args = append(args, service.Servers...)
			}
			if out, e := m.run("networksetup", args...); e != nil {
				if isRemovedMacNetworkServiceError(out, e) {
					fmt.Fprintf(os.Stderr, "dns: dropping unrecognized macOS network service %q from restore state\n", service.Name)
					continue
				}
				failed = append(failed, service)
				result = errors.Join(result, e)
				continue
			}
			restoredAny = true
		}
		if restoredAny && m.flush != nil {
			m.flush()
		}
		if result != nil {
			st.Services = failed
			return errors.Join(result, m.save(st))
		}
	case "resolved":
		if _, err := m.run("resolvectl", "revert", st.Interface); err != nil {
			if m.interfaceExists == nil || m.interfaceExists(st.Interface) {
				return err
			}
		}
	case "file":
		if st.SymlinkTarget != "" {
			if err := restoreSymlinkAtomic(m.resolvPath, st.SymlinkTarget); err != nil {
				return err
			}
		} else {
			if err := writeFileAtomic(m.resolvPath, st.Original, 0o644); err != nil {
				return err
			}
		}
	default:
		return fmt.Errorf("unknown saved DNS mode %q", st.Mode)
	}
	return os.Remove(m.path())
}
func (m dnsManager) restoreLegacyFile() error {
	backup := filepath.Join(m.directory, "resolv.conf.yumi")
	data, err := os.ReadFile(backup)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if err := writeFileAtomic(m.resolvPath, data, 0o644); err != nil {
		return err
	}
	return os.Remove(backup)
}
