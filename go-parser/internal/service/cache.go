package service

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"imageparser/internal/registry"
	"imageparser/types"
)

type cacheEntry struct {
	key        string
	parser     types.ImageParser
	capability registry.Capability
	header     types.HeaderInfo
	lastUsed   time.Time
	mu         sync.Mutex
}

type ParserCache struct {
	root     string
	ttl      time.Duration
	maxItems int
	registry *registry.Registry
	mu       sync.Mutex
	entries  map[int64]*cacheEntry
}

func NewParserCache(root string, ttl time.Duration, maxItems int, parserRegistry *registry.Registry) (*ParserCache, error) {
	abs, err := filepath.Abs(root)
	if err != nil {
		return nil, err
	}
	if maxItems <= 0 {
		maxItems = 128
	}
	clean := filepath.Clean(abs)
	if info, statErr := os.Lstat(clean); statErr == nil && info.Mode()&os.ModeSymlink != 0 {
		return nil, errors.New("SLIDE_CACHE_DIR_MUST_NOT_BE_SYMLINK")
	}
	return &ParserCache{root: clean, ttl: ttl, maxItems: maxItems, registry: parserRegistry, entries: make(map[int64]*cacheEntry)}, nil
}

func (c *ParserCache) Get(slideID int64) (*cacheEntry, error) {
	path, info, err := c.resolve(slideID)
	if err != nil {
		return nil, err
	}
	key := strings.Join([]string{path, strconv.FormatInt(info.Size(), 10), strconv.FormatInt(info.ModTime().UnixNano(), 10)}, ":")
	now := time.Now()

	c.mu.Lock()
	if existing := c.entries[slideID]; existing != nil && existing.key == key && now.Sub(existing.lastUsed) <= c.ttl {
		existing.lastUsed = now
		c.mu.Unlock()
		return existing, nil
	}
	c.mu.Unlock()

	parser, capability, err := c.registry.Open(path)
	if err != nil {
		return nil, err
	}
	header, err := parser.GetHeaderInfoFunc()
	if err != nil {
		closeImageParser(parser)
		return nil, fmt.Errorf("PARSER_METADATA_FAILED: %w", err)
	}
	created := &cacheEntry{key: key, parser: parser, capability: capability, header: header, lastUsed: now}

	c.mu.Lock()
	if existing := c.entries[slideID]; existing != nil && existing.key == key && now.Sub(existing.lastUsed) <= c.ttl {
		existing.lastUsed = now
		c.mu.Unlock()
		closeImageParser(parser)
		return existing, nil
	}
	replaced := c.entries[slideID]
	c.entries[slideID] = created
	evicted := c.evict(now)
	c.mu.Unlock()
	if replaced != nil && replaced != created {
		closeCacheEntry(replaced)
	}
	for _, item := range evicted {
		if item != replaced && item != created {
			closeCacheEntry(item)
		}
	}
	return created, nil
}

func (c *ParserCache) evict(now time.Time) []*cacheEntry {
	var evicted []*cacheEntry
	for id, item := range c.entries {
		if now.Sub(item.lastUsed) > c.ttl {
			delete(c.entries, id)
			evicted = append(evicted, item)
		}
	}
	for len(c.entries) > c.maxItems {
		var oldestID int64
		var oldest time.Time
		for id, item := range c.entries {
			if oldest.IsZero() || item.lastUsed.Before(oldest) {
				oldestID, oldest = id, item.lastUsed
			}
		}
		evicted = append(evicted, c.entries[oldestID])
		delete(c.entries, oldestID)
	}
	return evicted
}

func closeCacheEntry(item *cacheEntry) {
	if item == nil {
		return
	}
	item.mu.Lock()
	defer item.mu.Unlock()
	closeImageParser(item.parser)
}

func closeImageParser(parser types.ImageParser) {
	if closeable, ok := parser.(types.CloseableParser); ok {
		_ = closeable.Close()
	}
}

func (c *ParserCache) resolve(slideID int64) (string, os.FileInfo, error) {
	if slideID <= 0 {
		return "", nil, errors.New("invalid slide id")
	}
	dir := filepath.Join(c.root, strconv.FormatInt(slideID, 10))
	rel, err := filepath.Rel(c.root, dir)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
		return "", nil, errors.New("slide path escapes cache root")
	}
	dirInfo, err := os.Lstat(dir)
	if err != nil {
		if os.IsNotExist(err) {
			return "", nil, errors.New("LOCAL_FILE_MISSING")
		}
		return "", nil, fmt.Errorf("LOCAL_FILE_PREPARE_FAILED: %w", err)
	}
	if dirInfo.Mode()&os.ModeSymlink != 0 || !dirInfo.IsDir() {
		return "", nil, errors.New("LOCAL_FILE_NOT_REGULAR")
	}
	manifestPath := filepath.Join(dir, "manifest.json")
	manifestInfo, err := os.Lstat(manifestPath)
	if err != nil {
		if os.IsNotExist(err) {
			return c.resolveStandardSource(dir)
		}
		return "", nil, fmt.Errorf("LOCAL_FILE_PREPARE_FAILED: %w", err)
	}
	if manifestInfo.Mode()&os.ModeSymlink != 0 || !manifestInfo.Mode().IsRegular() {
		return "", nil, errors.New("LOCAL_FILE_NOT_REGULAR")
	}
	manifestFile, err := os.Open(manifestPath)
	if err != nil {
		return "", nil, fmt.Errorf("LOCAL_FILE_PREPARE_FAILED: %w", err)
	}
	defer manifestFile.Close()
	var manifest struct {
		SlideID    int64  `json:"slideId"`
		SourceFile string `json:"sourceFile"`
		Extension  string `json:"extension"`
		Size       int64  `json:"size"`
		MD5        string `json:"md5"`
	}
	if err := json.NewDecoder(io.LimitReader(manifestFile, 64*1024)).Decode(&manifest); err != nil {
		return "", nil, fmt.Errorf("LOCAL_FILE_NOT_REGULAR: invalid manifest: %w", err)
	}
	extension := strings.ToLower(manifest.Extension)
	if manifest.SlideID != slideID || manifest.SourceFile != "source."+extension || filepath.Base(manifest.SourceFile) != manifest.SourceFile || !isStandardSourceName(manifest.SourceFile) {
		return "", nil, errors.New("LOCAL_FILE_NOT_REGULAR: invalid manifest fields")
	}
	path := filepath.Join(dir, manifest.SourceFile)
	return c.resolveSource(path, manifest.Size, true)
}

func (c *ParserCache) resolveStandardSource(dir string) (string, os.FileInfo, error) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return "", nil, fmt.Errorf("LOCAL_FILE_PREPARE_FAILED: %w", err)
	}
	var candidates []string
	for _, entry := range entries {
		if isStandardSourceName(entry.Name()) {
			candidates = append(candidates, filepath.Join(dir, entry.Name()))
		}
	}
	if len(candidates) == 0 {
		return "", nil, errors.New("LOCAL_FILE_MISSING")
	}
	if len(candidates) != 1 {
		return "", nil, errors.New("LOCAL_FILE_NOT_REGULAR: multiple standard source files")
	}
	return c.resolveSource(candidates[0], 0, false)
}

func isStandardSourceName(name string) bool {
	if filepath.Base(name) != name || !strings.HasPrefix(name, "source.") {
		return false
	}
	extension := strings.TrimPrefix(name, "source.")
	if extension == "" || len(extension) > 20 {
		return false
	}
	for _, char := range extension {
		if (char < 'a' || char > 'z') && (char < '0' || char > '9') {
			return false
		}
	}
	return true
}

func (c *ParserCache) resolveSource(path string, expectedSize int64, verifySize bool) (string, os.FileInfo, error) {
	info, err := os.Lstat(path)
	if err != nil {
		if os.IsNotExist(err) {
			return "", nil, errors.New("LOCAL_FILE_MISSING")
		}
		return "", nil, fmt.Errorf("LOCAL_FILE_PREPARE_FAILED: %w", err)
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return "", nil, errors.New("LOCAL_FILE_NOT_REGULAR")
	}
	if verifySize && (expectedSize <= 0 || info.Size() != expectedSize) {
		return "", nil, fmt.Errorf("LOCAL_FILE_SIZE_MISMATCH: expected %d, got %d", expectedSize, info.Size())
	}
	if !verifySize && info.Size() <= 0 {
		return "", nil, errors.New("LOCAL_FILE_SIZE_MISMATCH: local source is empty")
	}
	resolved, err := filepath.EvalSymlinks(path)
	if err != nil {
		return "", nil, fmt.Errorf("LOCAL_FILE_PREPARE_FAILED: %w", err)
	}
	rel, err := filepath.Rel(c.root, resolved)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
		return "", nil, fmt.Errorf("resolved path escapes cache root")
	}
	return resolved, info, nil
}
