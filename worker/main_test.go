package main

import (
	"archive/zip"
	"bytes"
	"encoding/binary"
	"image"
	"image/jpeg"
	"io"
	"os"
	"path/filepath"
	"testing"
)

func TestJpegDecisions(t *testing.T) {
	name := filepath.Join(t.TempDir(), "page.tmp")
	for _, tc := range []struct {
		width, q int
		preset   string
		keep     bool
	}{
		{800, 70, "balanced", true}, {800, 70, "high", true}, {800, 82, "balanced", true},
		{800, 80, "high", false}, {800, 95, "balanced", false}, {1210, 70, "high", false},
		{1601, 60, "balanced", false}, {800, 50, "unknown", false},
	} {
		var b bytes.Buffer
		if err := jpeg.Encode(&b, image.NewRGBA(image.Rect(0, 0, tc.width, 20)), &jpeg.Options{Quality: tc.q}); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(name, b.Bytes(), 0600); err != nil {
			t.Fatal(err)
		}
		if keepOriginal(name, tc.preset) != tc.keep {
			t.Errorf("unexpected decision for %+v", tc)
		}
		if err := os.Truncate(name, int64(b.Len()-3)); err != nil {
			t.Fatal(err)
		}
		if keepOriginal(name, tc.preset) {
			t.Fatal("truncated JPEG accepted")
		}
	}
}

func TestWebPHeader(t *testing.T) {
	name := filepath.Join(t.TempDir(), "page.tmp")
	data := make([]byte, 1000)
	copy(data, "RIFF")
	binary.LittleEndian.PutUint32(data[4:], uint32(len(data)-8))
	copy(data[8:], "WEBPVP8 ")
	binary.LittleEndian.PutUint32(data[16:], uint32(len(data)-20))
	copy(data[23:], "\x9d\x01\x2a")
	binary.LittleEndian.PutUint16(data[26:], 100)
	binary.LittleEndian.PutUint16(data[28:], 100)
	check := func(preset string, want bool) {
		t.Helper()
		if err := os.WriteFile(name, data, 0600); err != nil {
			t.Fatal(err)
		}
		if keepOriginal(name, preset) != want {
			t.Errorf("unexpected WebP decision, expected %v", want)
		}
	}
	check("balanced", true)
	check("high", false)
	data[15] = 'L'
	check("balanced", false)
	data[15] = ' '
	data[16] -= 2
	check("balanced", false)
	data[16] += 2
	data = data[:500]
	check("balanced", false)
}

func TestPackContentAndOrder(t *testing.T) {
	dir := t.TempDir()
	r := request{Op: "pack", File: filepath.Join(dir, "capítulo.cbz.tmp"), Dir: dir, Names: []string{"002.jpg", "001.webp"}}
	contents := [][]byte{bytes.Repeat([]byte("ab"), 150000), []byte("second")}
	for i, name := range r.Names {
		if err := os.WriteFile(filepath.Join(dir, name), contents[i], 0600); err != nil {
			t.Fatal(err)
		}
	}
	result := handle(r)
	if !result.OK || result.Pages != 2 || result.Bytes != 300006 {
		t.Fatalf("bad result %+v", result)
	}
	if handle(r).OK {
		t.Fatal("must not overwrite an existing file")
	}
	z, err := zip.OpenReader(r.File)
	if err != nil {
		t.Fatal(err)
	}
	defer z.Close()
	if len(z.File) != 2 {
		t.Fatal("entry count")
	}
	for i, e := range z.File {
		f, err := e.Open()
		if err != nil {
			t.Fatal(err)
		}
		got, err := io.ReadAll(f)
		f.Close()
		if err != nil || !bytes.Equal(got, contents[i]) || e.Name != r.Names[i] {
			t.Fatal("unexpected entry")
		}
	}
}

func TestPackFailureDoesNotExposePartialArchive(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "001.jpg"), []byte("page"), 0600); err != nil {
		t.Fatal(err)
	}
	for _, names := range [][]string{nil, {"../001.jpg"}, {"001.jpg", "001.jpg"}, {"001.jpg", "002.jpg"}} {
		r := request{Op: "pack", File: filepath.Join(dir, "x.cbz.tmp"), Dir: dir, Names: names}
		if handle(r).OK {
			t.Fatal("accepted invalid manifest")
		}
		if _, err := os.Stat(r.File); !os.IsNotExist(err) {
			t.Fatal("left partial archive")
		}
	}
	if _, err := os.Stat(filepath.Join(dir, "001.jpg")); err != nil {
		t.Fatal("lost input")
	}
}
