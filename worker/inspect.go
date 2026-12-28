package main

import (
	"bytes"
	"encoding/binary"
	"image"
	"image/jpeg"
	"os"
)

// Small, bounded header reads. Unknown variants always go back to ImageIO.
func keepOriginal(path, preset string) bool {
	maxWidth, quality, bppPercent := 1600, 82, 100
	switch preset {
	case "high":
		maxWidth, quality, bppPercent = 1200, 70, 75
	case "balanced":
	default:
		return false
	}
	f, err := os.Open(path)
	if err != nil {
		return false
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil || !st.Mode().IsRegular() || st.Size() < 30 || st.Size() > 16<<20 {
		return false
	}
	var header [32]byte
	n, err := f.Read(header[:])
	if err != nil || n < 30 {
		return false
	}
	if string(header[:4]) == "RIFF" && string(header[8:16]) == "WEBPVP8 " {
		chunk := int64(binary.LittleEndian.Uint32(header[16:20]))
		if int64(binary.LittleEndian.Uint32(header[4:8]))+8 != st.Size() ||
			chunk < 10 || 20+chunk+(chunk&1) != st.Size() ||
			header[20]&1 != 0 || string(header[23:26]) != "\x9d\x01\x2a" {
			return false
		}
		w := int(binary.LittleEndian.Uint16(header[26:28]) & 0x3fff)
		h := int(binary.LittleEndian.Uint16(header[28:30]) & 0x3fff)
		// Re-encoding an already compact lossy WebP would cost another generation.
		return w > 0 && h > 0 && w <= maxWidth && st.Size()*800 <= int64(w)*int64(h)*int64(bppPercent)
	}
	if header[0] != 0xff || header[1] != 0xd8 {
		return false
	}
	var tail [2]byte
	if _, err := f.ReadAt(tail[:], st.Size()-2); err != nil || tail != [2]byte{0xff, 0xd9} {
		return false
	}
	data := make([]byte, min(st.Size(), 64<<10))
	if _, err := f.ReadAt(data, 0); err != nil {
		return false
	}
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(data))
	if err != nil || cfg.Width <= 0 || cfg.Height <= 0 || cfg.Width > maxWidth {
		return false
	}
	return alreadyQuantized(data, quality)
}

// Read the first 8-bit luminance DQT, respecting JPEG segment boundaries.
func luma(data []byte) []byte {
	if len(data) < 2 || data[0] != 0xff || data[1] != 0xd8 {
		return nil
	}
	for p := 2; p+4 <= len(data); {
		if data[p] != 0xff {
			return nil
		}
		marker := data[p+1]
		if marker == 0xda || marker == 0xd9 {
			return nil
		}
		size := int(binary.BigEndian.Uint16(data[p+2 : p+4]))
		if size < 2 || p+2+size > len(data) {
			return nil
		}
		if marker == 0xdb && size >= 67 && data[p+4] == 0 {
			return data[p+5 : p+69]
		}
		p += 2 + size
	}
	return nil
}

func reference(quality int) []byte {
	var b bytes.Buffer
	if jpeg.Encode(&b, image.NewGray(image.Rect(0, 0, 8, 8)), &jpeg.Options{Quality: quality}) != nil {
		return nil
	}
	return luma(b.Bytes())
}

var tables = map[int][]byte{70: reference(70), 82: reference(82)}

func alreadyQuantized(data []byte, quality int) bool {
	got, want := luma(data), tables[quality]
	if len(got) != 64 || len(want) != 64 {
		return false
	}
	for i, v := range got {
		if v < want[i] {
			return false
		}
	}
	return true
}
