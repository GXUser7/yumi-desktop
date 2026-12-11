//go:build unix

package main

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"syscall"
)

func installedServicePath() string {
	if isDarwin() {
		return "/Library/PrivilegedHelperTools/app.yumi.desktop.tunnel"
	}
	return "/usr/local/libexec/yumi-desktop/yumi-service"
}

// A root daemon must not keep executing a binary from a user-writable .app bundle. Copy the
// authorized binary into a protected location, and register that stable path with the manager.
func stageServiceBinary(source, destination string) error {
	directory := filepath.Dir(destination)
	if err := os.MkdirAll(directory, 0o755); err != nil {
		return err
	}
	info, err := os.Lstat(directory)
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 {
		return errors.New("service directory must not be a symlink")
	}
	owner, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return errors.New("service directory is writable by another account")
	}
	euid := uint32(os.Geteuid())
	if err := validateUnixServiceDirMode(owner.Uid, euid, info.Mode()); err != nil {
		return err
	}
	if source == destination {
		dstInfo, err := os.Lstat(destination)
		if err != nil {
			return err
		}
		if dstInfo.Mode()&os.ModeSymlink != 0 || !dstInfo.Mode().IsRegular() {
			return errors.New("service binary is not a regular file")
		}
		dstOwner, ok := dstInfo.Sys().(*syscall.Stat_t)
		if !ok || dstOwner.Uid != euid {
			return errors.New("service binary is owned by another account")
		}
		if euid == 0 {
			if err := os.Chown(destination, 0, 0); err != nil {
				return err
			}
		}
		return os.Chmod(destination, 0o755)
	}
	input, err := os.Open(source)
	if err != nil {
		return err
	}
	defer input.Close()
	output, err := os.CreateTemp(directory, ".yumi-service-*")
	if err != nil {
		return err
	}
	defer os.Remove(output.Name())
	_, err = io.Copy(output, input)
	if err == nil && euid == 0 {
		err = output.Chown(0, 0)
	}
	if err == nil {
		err = output.Chmod(0o755)
	}
	if err == nil {
		err = output.Sync()
	}
	closeErr := output.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(output.Name(), destination)
}
