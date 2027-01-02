package local.mangadl.reader;

import java.io.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

final class Chapter {
    private static final Pattern NAME = Pattern.compile("(.+\\.cbz)(?:\\.part(\\d{1,5}))?", Pattern.CASE_INSENSITIVE);
    private static final Pattern CAPTION = Pattern.compile("^Parte (\\d{1,5})/(\\d{1,5}) de ", Pattern.CASE_INSENSITIVE);
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    final String name;
    final String order;
    final long message;
    final int total;
    final Map<Integer,Long> parts = new TreeMap<>();

    Chapter(String name, long message, int total) {
        this.name = name;
        this.order = sortKey(name);
        this.message = message;
        this.total = total;
    }

    // History arrives newest first. Keep the most recent copy of each part.
    static void add(Map<String,Chapter> books, String file, String caption, long msg) {
        Matcher m = NAME.matcher(file);
        if (!m.matches()) return;
        int number = 1, count = 1;
        if (m.group(2) != null) {
            Matcher c = CAPTION.matcher(caption);
            if (!c.find()) return;
            number = Integer.parseInt(m.group(2));
            count = Integer.parseInt(c.group(2));
            if (number != Integer.parseInt(c.group(1)) || number < 1 || number > count) return;
        }
        String name = m.group(1);
        Chapter book = books.get(name);
        if (book == null) {
            book = new Chapter(name, msg, count);
            books.put(name, book);
        }
        if (count == book.total) book.parts.putIfAbsent(number, msg);
    }

    static String sortKey(String value) {
        value = value.toLowerCase(Locale.ROOT);
        Matcher m = DIGITS.matcher(value);
        StringBuilder b = new StringBuilder(value.length()+12);
        int end = 0;
        while (m.find()) {
            b.append(value, end, m.start());
            int first = m.start();
            while (first+1 < m.end() && value.charAt(first)=='0') first++;
            end = m.end();
            b.append((char)(end-first)).append(value,first,end);
        }
        return b.append(value,end,value.length()).toString();
    }

    static List<ZipEntry> pages(ZipFile zip) throws IOException {
        List<ZipEntry> list = new ArrayList<>();
        Enumeration<? extends ZipEntry> items = zip.entries();
        while (items.hasMoreElements()) {
            ZipEntry item = items.nextElement();
            String name = item.getName().toLowerCase(Locale.ROOT);
            if (!item.isDirectory() && !name.startsWith("__macosx/") &&
                    name.matches(".*\\.(jpg|jpeg|png|webp|gif|bmp|avif)") &&
                    item.getSize() > 0 && item.getSize() <= 64L*1024*1024) list.add(item);
        }
        if (list.isEmpty()) throw new IOException("Nenhuma imagem compatível no CBZ");
        list.sort(Comparator.comparing(e -> sortKey(e.getName())));
        return list;
    }

    static void join(List<File> files, File target) throws IOException {
        byte[] buffer = new byte[65536];
        try (OutputStream out = new FileOutputStream(target)) {
            for (File part : files) try (InputStream in = new FileInputStream(part)) {
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            }
        }
    }
}
