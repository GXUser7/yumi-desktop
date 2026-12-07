//go:build unix

package main

import (
	"errors"
	"net"
	"os/exec"
	"strings"
)

type unixProxyRunner func(name string, args ...string) (string, error)

func defaultUnixProxyRunner(name string, args ...string) (string, error) {
	out, err := exec.Command(name, args...).CombinedOutput()
	return strings.TrimSpace(string(out)), err
}

func gnomeIgnoreHosts(bypassLAN bool) string {
	if !bypassLAN {
		return "['localhost', '127.0.0.0/8', '::1']"
	}
	return "['localhost', '127.0.0.0/8', '10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16', '169.254.0.0/16', '100.64.0.0/10', '26.0.0.0/8', '::1']"
}

func applySystemProxy(httpAddr, socksAddr string, bypassLAN bool) (string, error) {
	return applySystemProxyUnix(httpAddr, socksAddr, bypassLAN, isDarwin(), defaultUnixProxyRunner)
}

func applySystemProxyUnix(httpAddr, socksAddr string, bypassLAN bool, darwin bool, run unixProxyRunner) (string, error) {
	if httpAddr == "" {
		return "", errors.New("empty proxy address")
	}
	// On macOS, modifying system network proxy settings via networksetup requires admin
	// authorization on many configurations; keep unprivileged portable proxy strictly local
	// and never hang or prompt for privileges here.
	if darwin {
		return "local_proxy_only", nil
	}
	httpHost, httpPort, err := net.SplitHostPort(httpAddr)
	if err != nil {
		return "local_proxy_only", nil
	}
	socksHost, socksPort, err := net.SplitHostPort(socksAddr)
	if err != nil {
		socksHost, socksPort = httpHost, "0"
	}
	if _, err := run("gsettings", "get", "org.gnome.system.proxy", "mode"); err != nil {
		return "local_proxy_only", nil
	}
	existing, err := readProxyState()
	if err != nil {
		return "", err
	}
	if existing == nil || !existing.Active {
		readVal := func(schema, key string) string {
			v, _ := run("gsettings", "get", schema, key)
			return v
		}
		st := &proxyState{
			Active:           true,
			Mode:             "gnome",
			GnomeMode:        readVal("org.gnome.system.proxy", "mode"),
			GnomeHttpHost:    readVal("org.gnome.system.proxy.http", "host"),
			GnomeHttpPort:    readVal("org.gnome.system.proxy.http", "port"),
			GnomeHttpsHost:   readVal("org.gnome.system.proxy.https", "host"),
			GnomeHttpsPort:   readVal("org.gnome.system.proxy.https", "port"),
			GnomeSocksHost:   readVal("org.gnome.system.proxy.socks", "host"),
			GnomeSocksPort:   readVal("org.gnome.system.proxy.socks", "port"),
			GnomeIgnoreHosts: readVal("org.gnome.system.proxy", "ignore-hosts"),
		}
		if err := writeProxyState(st); err != nil {
			return "", err
		}
	}
	steps := [][]string{
		{"set", "org.gnome.system.proxy.http", "host", httpHost},
		{"set", "org.gnome.system.proxy.http", "port", httpPort},
		{"set", "org.gnome.system.proxy.https", "host", httpHost},
		{"set", "org.gnome.system.proxy.https", "port", httpPort},
		{"set", "org.gnome.system.proxy.socks", "host", socksHost},
		{"set", "org.gnome.system.proxy.socks", "port", socksPort},
		{"set", "org.gnome.system.proxy", "ignore-hosts", gnomeIgnoreHosts(bypassLAN)},
		{"set", "org.gnome.system.proxy", "mode", "manual"},
	}
	for _, args := range steps {
		if _, err := run("gsettings", args...); err != nil {
			_ = restoreSystemProxyUnix(run)
			return "local_proxy_only", nil
		}
	}
	return "", nil
}

func restoreSystemProxy() error {
	return restoreSystemProxyUnix(defaultUnixProxyRunner)
}

func restoreSystemProxyUnix(run unixProxyRunner) error {
	st, err := readProxyState()
	if err != nil || st == nil {
		return err
	}
	if st.Mode == "gnome" {
		var result error
		setIf := func(schema, key, value string) {
			if strings.TrimSpace(value) == "" {
				return
			}
			if _, e := run("gsettings", "set", schema, key, value); e != nil {
				result = errors.Join(result, e)
			}
		}
		setIf("org.gnome.system.proxy", "mode", st.GnomeMode)
		setIf("org.gnome.system.proxy.http", "host", st.GnomeHttpHost)
		setIf("org.gnome.system.proxy.http", "port", st.GnomeHttpPort)
		setIf("org.gnome.system.proxy.https", "host", st.GnomeHttpsHost)
		setIf("org.gnome.system.proxy.https", "port", st.GnomeHttpsPort)
		setIf("org.gnome.system.proxy.socks", "host", st.GnomeSocksHost)
		setIf("org.gnome.system.proxy.socks", "port", st.GnomeSocksPort)
		setIf("org.gnome.system.proxy", "ignore-hosts", st.GnomeIgnoreHosts)
		if result != nil {
			return result
		}
	}
	return clearProxyState()
}
