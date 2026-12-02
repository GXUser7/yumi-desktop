//go:build windows

package main

import (
	"errors"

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

func windowsProxyOverride(bypassLAN bool) string {
	if !bypassLAN {
		return "<local>;localhost;127.*;[::1]"
	}
	return "<local>;localhost;127.*;10.*;172.16.*;172.17.*;172.18.*;172.19.*;172.20.*;172.21.*;172.22.*;172.23.*;172.24.*;172.25.*;172.26.*;172.27.*;172.28.*;172.29.*;172.30.*;172.31.*;192.168.*;[::1]"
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
