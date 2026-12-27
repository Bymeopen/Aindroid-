// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"testing"
)

// iOS can write where its preferences are: a link it left at the staging name must not have
// fwprep write over one of the app's own files.
func TestMergePlistDoesNotFollowStagingLink(t *testing.T) {
	dir := t.TempDir()
	own, path := filepath.Join(dir, "own"), filepath.Join(dir, "prefs", "x.plist")
	if err := os.WriteFile(own, []byte("the app's"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(own, path+".tmp"); err != nil {
		t.Fatal(err)
	}
	if err := mergePlist(path, map[string]any{"a": true}); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(own); string(b) != "the app's" {
		t.Fatalf("written through the link: %d bytes", len(b))
	}
	if fi, err := os.Lstat(path); err != nil || !fi.Mode().IsRegular() {
		t.Fatalf("%s is not a file of its own: %v %v", path, fi, err)
	}
}
