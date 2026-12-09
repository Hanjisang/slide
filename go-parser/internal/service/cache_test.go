package service

import (
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"

	"imageparser/internal/registry"
)

func TestResolveUsesManifestSourceAndIgnoresPartFiles(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "42")
	if err := os.Mkdir(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(dir, "source.kfb")
	if err := os.WriteFile(source, []byte("complete"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "source.kfb.part"), []byte("newer-partial"), 0o644); err != nil {
		t.Fatal(err)
	}
	manifest := fmt.Sprintf(`{"slideId":42,"sourceFile":"source.kfb","extension":"kfb","size":%d,"md5":"unused"}`, len("complete"))
	if err := os.WriteFile(filepath.Join(dir, "manifest.json"), []byte(manifest), 0o644); err != nil {
		t.Fatal(err)
	}
	cache, err := NewParserCache(root, time.Minute, 10, registry.New())
	if err != nil {
		t.Fatal(err)
	}
	path, _, err := cache.resolve(42)
	if err != nil {
		t.Fatal(err)
	}
	if path != source {
		t.Fatalf("resolved %s, expected %s", path, source)
	}
}

func TestResolveStandardSourceWithoutManifest(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "42")
	if err := os.Mkdir(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(dir, "source.kfb")
	if err := os.WriteFile(source, []byte("complete"), 0o644); err != nil {
		t.Fatal(err)
	}
	cache, err := NewParserCache(root, time.Minute, 10, registry.New())
	if err != nil {
		t.Fatal(err)
	}
	path, _, err := cache.resolve(42)
	if err != nil {
		t.Fatal(err)
	}
	if path != source {
		t.Fatalf("resolved %s, expected %s", path, source)
	}
}

func TestResolveRejectsMultipleStandardSourcesWithoutManifest(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "42")
	if err := os.Mkdir(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"source.kfb", "source.svs"} {
		if err := os.WriteFile(filepath.Join(dir, name), []byte("complete"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	cache, err := NewParserCache(root, time.Minute, 10, registry.New())
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := cache.resolve(42); err == nil || err.Error() != "LOCAL_FILE_NOT_REGULAR: multiple standard source files" {
		t.Fatalf("expected LOCAL_FILE_NOT_REGULAR, got %v", err)
	}
}

func TestResolveRejectsPartFileWithoutManifest(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "42")
	if err := os.Mkdir(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "source.kfb.part"), []byte("partial"), 0o644); err != nil {
		t.Fatal(err)
	}
	cache, err := NewParserCache(root, time.Minute, 10, registry.New())
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := cache.resolve(42); err == nil || err.Error() != "LOCAL_FILE_MISSING" {
		t.Fatalf("expected LOCAL_FILE_MISSING, got %v", err)
	}
}
