//go:build unix

package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestServiceCopyIsAtomicExecutableAndRefusesWritableOrSymlinkDirectories(t *testing.T) {
	directory := t.TempDir()
	source := filepath.Join(directory, "source")
	if err := os.WriteFile(source, []byte("authorized binary"), 0o600); err != nil {
		t.Fatal(err)
	}
	destination := filepath.Join(directory, "protected", "helper")
	if err := stageServiceBinary(source, destination); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(destination)
	if err != nil || string(data) != "authorized binary" {
		t.Fatal("copied the wrong binary")
	}
	info, _ := os.Stat(destination)
	if info.Mode().Perm() != 0o755 {
		t.Fatal("helper is not protected and executable")
	}
	if err := stageServiceBinary(destination, destination); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(filepath.Dir(destination), 0o777); err != nil {
		t.Fatal(err)
	}
	if err := stageServiceBinary(source, destination); err == nil {
		t.Fatal("accepted a user-writable service directory")
	}
	if err := os.Chmod(filepath.Dir(destination), 0o775); err != nil {
		t.Fatal(err)
	}
	if err := stageServiceBinary(source, destination); err == nil {
		t.Fatal("accepted a non-sticky group-writable 0775 service directory")
	}
	if err := os.Chmod(filepath.Dir(destination), os.ModeSticky|0o777); err != nil {
		t.Fatal(err)
	}
	if err := stageServiceBinary(source, destination); err == nil {
		t.Fatal("accepted a sticky world-writable 1777 service directory")
	}
	if os.Geteuid() != 0 {
		if err := os.Chmod(filepath.Dir(destination), os.ModeSticky|0o775); err != nil {
			t.Fatal(err)
		}
		if err := stageServiceBinary(source, destination); err == nil {
			t.Fatal("accepted a non-root sticky group-writable 1775 service directory")
		}
	}
	if err := os.Chmod(filepath.Dir(destination), 0o755); err != nil {
		t.Fatal(err)
	}
	alias := filepath.Join(directory, "alias")
	if err := os.Symlink(filepath.Dir(destination), alias); err != nil {
		t.Fatal(err)
	}
	if err := stageServiceBinary(source, filepath.Join(alias, "helper")); err == nil {
		t.Fatal("accepted a redirected helper directory")
	}

	// Pre-planted symlink at destination must be atomically replaced without modifying its target.
	victim := filepath.Join(directory, "victim")
	if err := os.WriteFile(victim, []byte("untouched"), 0o600); err != nil {
		t.Fatal(err)
	}
	linkDest := filepath.Join(filepath.Dir(destination), "symlink-helper")
	if err := os.Symlink(victim, linkDest); err != nil {
		t.Fatal(err)
	}
	if err := stageServiceBinary(linkDest, linkDest); err == nil {
		t.Fatal("accepted source==destination symlink")
	}
	if err := stageServiceBinary(source, linkDest); err != nil {
		t.Fatalf("failed to replace pre-planted destination symlink: %v", err)
	}
	if dstInfo, err := os.Lstat(linkDest); err != nil || dstInfo.Mode()&os.ModeSymlink != 0 || !dstInfo.Mode().IsRegular() {
		t.Fatalf("destination is not a regular file after staging: info=%v err=%v", dstInfo, err)
	}
	if victimData, err := os.ReadFile(victim); err != nil || string(victimData) != "untouched" {
		t.Fatalf("staging followed destination symlink into victim: data=%q err=%v", string(victimData), err)
	}
}

func TestValidateUnixServiceDirModePermitsRootSticky1775Only(t *testing.T) {
	if err := validateUnixServiceDirMode(0, 0, os.ModeDir|os.ModeSticky|0o775); err != nil {
		t.Fatalf("root-owned sticky 1775 should be accepted: %v", err)
	}
	if err := validateUnixServiceDirMode(0, 0, os.ModeDir|0o775); err == nil {
		t.Fatal("non-sticky 0775 must be rejected")
	}
	if err := validateUnixServiceDirMode(0, 0, os.ModeDir|os.ModeSticky|0o777); err == nil {
		t.Fatal("sticky world-writable 1777 must be rejected")
	}
	if err := validateUnixServiceDirMode(501, 501, os.ModeDir|os.ModeSticky|0o775); err == nil {
		t.Fatal("non-root 1775 must be rejected")
	}
}
