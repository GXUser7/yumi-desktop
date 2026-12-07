//go:build windows

package main

import (
	"errors"
	"fmt"
	"strings"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

const internetSettingsKey = `Software\Microsoft\Windows\CurrentVersion\Internet Settings`

const (
	internetOptionSettingsChanged = 39
	internetOptionRefresh         = 37
)

var (
	wininetDLL        = windows.NewLazySystemDLL("wininet.dll")
	internetSetOption = wininetDLL.NewProc("InternetSetOptionW")
)

type windowsProxyBackend struct {
	capture func() (*proxyState, error)
	apply   func(httpAddr string, override string) error
	restore func(st *proxyState) error
	notify  func()
}

var defaultWindowsProxyBackend = windowsProxyBackend{
	capture: captureWindowsProxySettings,
	apply:   writeWindowsProxySettings,
	restore: restoreWindowsProxySettings,
	notify:  notifyWindowsProxyChange,
}

var windowsLANProxyOverride = buildWindowsLANProxyOverride()

func buildWindowsLANProxyOverride() string {
	// WinINet ProxyOverride matches wildcard prefixes rather than CIDR masks. Include RFC 1918,
	// RFC 3927 link-local, RFC 6598 CGNAT/Tailscale (100.64.0.0/10), and Radmin VPN (26.0.0.0/8).
	entries := make([]string, 0, 88)
	entries = append(entries, "<local>", "localhost", "127.*", "10.*")
	for second := 16; second <= 31; second++ {
		entries = append(entries, fmt.Sprintf("172.%d.*", second))
	}
	entries = append(entries, "192.168.*", "169.254.*")
	for second := 64; second <= 127; second++ {
		entries = append(entries, fmt.Sprintf("100.%d.*", second))
	}
	entries = append(entries, "26.*", "[::1]")
	return strings.Join(entries, ";")
}

func windowsProxyOverride(bypassLAN bool) string {
	if !bypassLAN {
		return "<local>;localhost;127.*;[::1]"
	}
	return windowsLANProxyOverride
}

func captureWindowsProxySettings() (*proxyState, error) {
	key, err := registry.OpenKey(registry.CURRENT_USER, internetSettingsKey, registry.QUERY_VALUE)
	if errors.Is(err, registry.ErrNotExist) {
		return &proxyState{Active: true, Mode: "windows"}, nil
	}
	if err != nil {
		return nil, err
	}
	defer key.Close()
	st := &proxyState{Active: true, Mode: "windows"}
	if v, _, err := key.GetIntegerValue("ProxyEnable"); err == nil {
		st.WinEnablePresent = true
		st.WinEnable = uint32(v)
	}
	if v, _, err := key.GetStringValue("ProxyServer"); err == nil {
		st.WinServerPresent = true
		st.WinServer = v
	}
	if v, _, err := key.GetStringValue("ProxyOverride"); err == nil {
		st.WinOverridePresent = true
		st.WinOverride = v
	}
	return st, nil
}

func writeWindowsProxySettings(httpAddr string, override string) error {
	key, _, err := registry.CreateKey(registry.CURRENT_USER, internetSettingsKey, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer key.Close()
	if err := key.SetDWordValue("ProxyEnable", 1); err != nil {
		return err
	}
	if err := key.SetStringValue("ProxyServer", httpAddr); err != nil {
		return err
	}
	return key.SetStringValue("ProxyOverride", override)
}

func restoreWindowsProxySettings(st *proxyState) error {
	key, _, err := registry.CreateKey(registry.CURRENT_USER, internetSettingsKey, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer key.Close()
	var result error
	if st.WinEnablePresent {
		result = errors.Join(result, key.SetDWordValue("ProxyEnable", st.WinEnable))
	} else {
		if err := key.SetDWordValue("ProxyEnable", 0); err != nil {
			result = errors.Join(result, err)
		}
	}
	if st.WinServerPresent {
		result = errors.Join(result, key.SetStringValue("ProxyServer", st.WinServer))
	} else if err := key.DeleteValue("ProxyServer"); err != nil && !errors.Is(err, registry.ErrNotExist) {
		result = errors.Join(result, err)
	}
	if st.WinOverridePresent {
		result = errors.Join(result, key.SetStringValue("ProxyOverride", st.WinOverride))
	} else if err := key.DeleteValue("ProxyOverride"); err != nil && !errors.Is(err, registry.ErrNotExist) {
		result = errors.Join(result, err)
	}
	return result
}

func notifyWindowsProxyChange() {
	_, _, _ = internetSetOption.Call(0, internetOptionSettingsChanged, 0, 0)
	_, _, _ = internetSetOption.Call(0, internetOptionRefresh, 0, 0)
}

func applySystemProxy(httpAddr, _ string, bypassLAN bool) (string, error) {
	return applySystemProxyWithBackend(defaultWindowsProxyBackend, httpAddr, bypassLAN)
}

func applySystemProxyWithBackend(backend windowsProxyBackend, httpAddr string, bypassLAN bool) (string, error) {
	if httpAddr == "" {
		return "", errors.New("empty proxy address")
	}
	existing, err := readProxyState()
	if err != nil {
		return "", err
	}
	if existing == nil || !existing.Active {
		st, err := backend.capture()
		if err != nil {
			return "", err
		}
		if err := writeProxyState(st); err != nil {
			return "", err
		}
	}
	if err := backend.apply(httpAddr, windowsProxyOverride(bypassLAN)); err != nil {
		return "", err
	}
	if backend.notify != nil {
		backend.notify()
	}
	return "", nil
}

func restoreSystemProxy() error {
	return restoreSystemProxyWithBackend(defaultWindowsProxyBackend)
}

func restoreSystemProxyWithBackend(backend windowsProxyBackend) error {
	st, err := readProxyState()
	if err != nil || st == nil {
		return err
	}
	if st.Mode == "windows" {
		if err := backend.restore(st); err != nil {
			return err
		}
		if backend.notify != nil {
			backend.notify()
		}
	}
	return clearProxyState()
}
