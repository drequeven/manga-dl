package local.mangadl.reader;

import android.content.Context;
import android.graphics.*;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

final class Covers {
    private final File directory;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final LruCache<String,Bitmap> recent = new LruCache<>(24);

    Covers(Context context) {
        directory = new File(context.getCacheDir(),"topic-covers");
    }

    private File file(String key) {
        return new File(directory,key.replace('/','_')+".jpg");
    }
    boolean exists(String key) { return file(key).isFile(); }

    void bind(ImageView view, String key) {
        view.setTag(key);
        Bitmap hit = recent.get(key);
        view.setImageBitmap(hit);
        if (hit != null) return;
        io.submit(() -> {
            if (!file(key).isFile()) return;
            Bitmap decoded = BitmapFactory.decodeFile(file(key).getPath());
            if (decoded == null) return;
            recent.put(key,decoded);
            view.post(() -> {
                if (key.equals(view.getTag())) view.setImageBitmap(decoded);
            });
        });
    }

    // Only inspect files already available on this device. Never extract ZIP paths.
    void fromLocal(String key, File archive, Runnable refresh) {
        io.submit(() -> {
            if (file(key).exists() || !archive.isFile()) return;
            try (ZipFile zip = new ZipFile(archive)) {
                ZipEntry first = Chapter.pages(zip).get(0);
                BitmapFactory.Options opt = new BitmapFactory.Options();
                opt.inJustDecodeBounds = true;
                try (InputStream in = zip.getInputStream(first)) { BitmapFactory.decodeStream(in,null,opt); }
                opt.inJustDecodeBounds = false;
                opt.inSampleSize = 1;
                while (Math.max(opt.outWidth,opt.outHeight)/opt.inSampleSize > 640) opt.inSampleSize *= 2;
                try (InputStream in = zip.getInputStream(first)) {
                    if (save(key,BitmapFactory.decodeStream(in,null,opt))) refresh.run();
                }
            } catch (IOException | RuntimeException ignored) { }
        });
    }

    void firstPage(String key, Bitmap image) {
        io.submit(() -> save(key,image));
    }

    private boolean save(String key,Bitmap image) {
        if (image == null || file(key).exists()) return false;
        float scale = Math.min(1f,320f/Math.max(image.getWidth(),image.getHeight()));
        Bitmap small = Bitmap.createScaledBitmap(image,Math.max(1,Math.round(image.getWidth()*scale)),
            Math.max(1,Math.round(image.getHeight()*scale)),true);
        directory.mkdirs();
        File target = file(key);
        try (OutputStream out = new FileOutputStream(target)) {
            if (!small.compress(Bitmap.CompressFormat.JPEG,80,out)) throw new IOException();
        } catch (IOException ignored) { target.delete(); return false; }
        recent.put(key,small);
        File[] all = directory.listFiles();
        if (all != null) {
            long bytes = 0;
            for (File f: all) bytes += f.length();
            if (bytes > 12L*1024*1024) {
                Arrays.sort(all,Comparator.comparingLong(File::lastModified));
                for (File f: all) {
                    if (bytes <= 12L*1024*1024) break;
                    long size = f.length();
                    if (f.delete()) bytes -= size;
                }
            }
        }
        return true;
    }

    void clear() {
        clear(()->{});
    }
    void clear(Runnable done) {
        io.submit(() -> {
            recent.evictAll();
            File[] files = directory.listFiles();
            if (files != null) for (File f : files) f.delete();
            done.run();
        });
    }
    void close() { io.shutdown(); }
}
