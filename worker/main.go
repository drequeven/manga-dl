// Command pages operates on the catalog's temporary files. One request and one
// response per line, on inherited pipes only. No listeners or network clients.
package main

import (
	"archive/zip"
	"bufio"
	"compress/flate"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
)

type request struct {
	Op     string
	File   string
	Preset string
	Dir    string
	Names  []string
}

type response struct {
	OK    bool
	Keep  bool
	Pages int
	Bytes int64
}

func handle(r request) response {
	switch r.Op {
	case "hello":
		return response{OK: true}
	case "inspect":
		return response{OK: true, Keep: keepOriginal(r.File, r.Preset)}
	case "pack":
		n, err := pack(r)
		if err == nil {
			return response{OK: true, Pages: len(r.Names), Bytes: n}
		}
	}
	return response{}
}

func main() {
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 4096), 2<<20)
	enc := json.NewEncoder(os.Stdout)
	for scanner.Scan() {
		var r request
		var result response
		if json.Unmarshal(scanner.Bytes(), &r) == nil {
			result = handle(r)
		}
		if enc.Encode(result) != nil {
			return
		}
	}
}

var pageName = regexp.MustCompile("^[0-9]+[.](jpg|jpeg|png|webp|avif)$")

func pack(r request) (int64, error) {
	if len(r.Names) == 0 || !strings.HasSuffix(r.File, ".cbz.tmp") {
		return 0, errors.New("invalid manifest")
	}
	seen := make(map[string]bool, len(r.Names))
	for _, name := range r.Names {
		if !pageName.MatchString(name) || seen[name] {
			return 0, errors.New("invalid page")
		}
		seen[name] = true
	}
	out, err := os.OpenFile(r.File, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return 0, err
	}
	written, err := writeArchive(out, r.Dir, r.Names)
	closeErr := out.Close()
	if err != nil || closeErr != nil {
		os.Remove(r.File)
		return 0, errors.Join(err, closeErr)
	}
	return written, nil
}

func writeArchive(out io.Writer, dir string, names []string) (int64, error) {
	z := zip.NewWriter(out)
	// ZIP finishes each entry before starting the next. Reuse the compressor
	// and copy buffer across pages, without keeping a whole page in RAM.
	compressor, err := flate.NewWriter(io.Discard, flate.DefaultCompression)
	if err != nil {
		return 0, err
	}
	z.RegisterCompressor(zip.Deflate, func(w io.Writer) (io.WriteCloser, error) {
		compressor.Reset(w)
		return compressor, nil
	})
	buf := make([]byte, 128<<10)
	var total int64
	for _, name := range names {
		path := filepath.Join(dir, name)
		info, err := os.Lstat(path)
		if err != nil {
			return 0, err
		}
		if !info.Mode().IsRegular() || info.Size() == 0 {
			return 0, errors.New("not a page")
		}
		dst, err := z.Create(name)
		if err != nil {
			return 0, err
		}
		src, err := os.Open(path)
		if err != nil {
			return 0, err
		}
		n, err := io.CopyBuffer(dst, struct{ io.Reader }{src}, buf)
		closeErr := src.Close()
		if err != nil || closeErr != nil {
			return 0, errors.Join(err, closeErr)
		}
		if n != info.Size() {
			return 0, io.ErrUnexpectedEOF
		}
		total += n
	}
	return total, z.Close()
}
