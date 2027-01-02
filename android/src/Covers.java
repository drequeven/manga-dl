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
    private final ExecutorService remote = Executors.newSingleThreadExecutor();
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private final LruCache<String,Bitmap> recent = new LruCache<>(24);

    Covers(Context context) {
        directory = new File(context.getCacheDir(),"topic-covers");
    }

    private File file(String key) {
        return new File(directory,key.replace('/','_')+".jpg");
    }
    boolean exists(String key) { return file(key).isFile(); }

    void fromTelegram(Main page,ImageView view,String key,long msg,int id) {
        String pref="cover:"+key;
        if (page.prefs.getLong(pref,0)==msg && exists(key)) return;
        if (!queued.add(key)) return;
        int token=page.generation;
        remote.submit(()->{
            try {
                if (token!=page.generation) return;
                org.json.JSONObject local=page.tg.call("downloadFile","file_id",id,"priority",3,"synchronous",true)
                    .getJSONObject("local");
                if (!local.optBoolean("is_downloading_completed")) return;
                File downloaded=new File(local.getString("path"));
                if (downloaded.length()>2*1024*1024) return;
                Bitmap art=BitmapFactory.decodeFile(downloaded.getPath());
                if (art==null || token!=page.generation) return;
                io.submit(()->{
                    if (token!=page.generation) return;
                    if (save(key,art,true)) {
                        page.prefs.edit().putLong(pref,msg).apply();
                        page.ui(token,()->{ if (key.equals(view.getTag())) bind(view,key); });
                    }
                }).get();
            } catch(Exception ignored) { /* Keep the previous preview on network errors. */ }
            finally { queued.remove(key); }
        });
    }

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
        return save(key,image,false);
    }
    private boolean save(String key,Bitmap image,boolean replace) {
        if (image == null || (!replace && file(key).exists())) return false;
        float scale = Math.min(1f,320f/Math.max(image.getWidth(),image.getHeight()));
        Bitmap small = Bitmap.createScaledBitmap(image,Math.max(1,Math.round(image.getWidth()*scale)),
            Math.max(1,Math.round(image.getHeight()*scale)),true);
        directory.mkdirs();
        File target = file(key);
        File temp = new File(directory,"pending.tmp");
        try (OutputStream out = new FileOutputStream(temp)) {
            if (!small.compress(Bitmap.CompressFormat.JPEG,80,out)) throw new IOException();
        } catch (IOException ignored) { temp.delete(); return false; }
        if (!temp.renameTo(target)) { temp.delete(); return false; }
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
    void close() { remote.shutdownNow(); io.shutdown(); }
}
