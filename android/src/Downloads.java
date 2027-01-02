package local.mangadl.reader;

import android.content.*;
import android.net.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.zip.*;

final class Downloads {
    static final long MIB=1024L*1024;
    final Context context;
    final SharedPreferences prefs;
    final Library db;
    final File folder;
    final Telegram tg=Telegram.instance;
    private final Object transfers=new Object();
    private final ConnectivityManager network;
    private volatile int queuedFile;
    volatile String active="";
    final ConnectivityManager.NetworkCallback watch=new ConnectivityManager.NetworkCallback() {
        @Override public void onLost(Network n) { if (prefs.getBoolean("wifi",true)) cancel(); }
        @Override public void onCapabilitiesChanged(Network n,NetworkCapabilities cap) {
            if (prefs.getBoolean("wifi",true) && !cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) cancel();
        }
    };

    Downloads(Context c,SharedPreferences preferences,Library library) {
        context=c.getApplicationContext();
        prefs=preferences;
        db=library;
        folder=new File(c.getFilesDir(),"chapters");
        folder.mkdirs();
        network=c.getSystemService(ConnectivityManager.class);
        network.registerDefaultNetworkCallback(watch);
    }
    void close() { cancel(); network.unregisterNetworkCallback(watch); }
    boolean allowed() {
        if (!prefs.getBoolean("wifi",true)) return true;
        NetworkCapabilities cap=network.getNetworkCapabilities(network.getActiveNetwork());
        return cap!=null && cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }
    void cancel() {
        int id=queuedFile;
        if (id!=0) tg.send("cancelDownloadFile","file_id",id,"only_if_pending",false);
    }
    static String path(String key,long msg) { return key.replace('/','_')+"_"+msg+".cbz"; }
    static long size(File file) {
        if (!file.isDirectory()) return file.length();
        File[] files=file.listFiles();
        long sum=0;
        if (files!=null) for(File f:files) sum+=size(f);
        return sum;
    }
    static String mb(long bytes) { return String.format(Locale.ROOT,"%.2f MiB",bytes/(double)MIB); }

    synchronized long trim(boolean clear) {
        if (clear) new File(context.getCacheDir(),"chapter.cbz").delete();
        File[] partial=folder.listFiles((d,n)->n.endsWith(".part"));
        if (partial!=null) for (File f:partial)
            if (System.currentTimeMillis()-f.lastModified()>86400000L) f.delete();
        long limit=clear ? 0 : prefs.getInt("limit",512)*MIB;
        int days=prefs.getInt("days",30);
        Set<String> pinned=new HashSet<>();
        for (String[] entry:db.favorites()) pinned.add(entry[0]);
        File[] files=folder.listFiles((d,n)->n.endsWith(".cbz") && !pinned.contains(n));
        if (files==null) return 0;
        long used=0;
        for (File f:files) used+=f.length();
        Arrays.sort(files,Comparator.comparingLong(File::lastModified));
        long cutoff=System.currentTimeMillis()-days*86400000L;
        for (File f:files) {
            if (active.equals(f.getName())) continue;
            if (used<=limit && (days==0 || f.lastModified()>=cutoff)) break;
            long bytes=f.length();
            if (f.delete()) used-=bytes;
        }
        return used;
    }
    synchronized void erase() {
        new File(context.getCacheDir(),"chapter.cbz").delete();
        File[] files=folder.listFiles();
        if (files!=null) for (File file:files) file.delete();
        db.reset(true);
    }
    void check(boolean auto) throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || (auto && !allowed())) throw new InterruptedException();
    }

    File obtain(String key,Chapter chapter,boolean auto) throws Exception {
        synchronized(transfers) {
            check(auto);
            return transfer(key,chapter,auto);
        }
    }
    private File transfer(String key,Chapter chapter,boolean auto) throws Exception {
        String name=path(key,chapter.message);
        File target=new File(folder,name);
        if (!auto) active=name;
        if (target.isFile()) {
            if (!auto) target.setLastModified(System.currentTimeMillis());
            return target;
        }
        check(auto);
        long chat=Long.parseLong(key.split("/")[0]);
        JSONArray messages=tg.call("getMessages","chat_id",chat,
            "message_ids",new JSONArray(chapter.parts.values())).getJSONArray("messages");
        if (messages.length()!=chapter.total) throw new IOException();
        List<Integer> ids=new ArrayList<>();
        List<File> parts=new ArrayList<>();
        File temp=File.createTempFile("reader-",".part",folder);
        try {
            long bytes=0;
            for (int i=0;i<messages.length();i++) {
                JSONObject msg=messages.getJSONObject(i);
                if (msg.getLong("id")!=chapter.parts.get(i+1)) throw new IOException();
                JSONObject file=msg.getJSONObject("content").getJSONObject("document").getJSONObject("document");
                bytes+=file.optLong("size");
                ids.add(file.getInt("id"));
            }
            if (auto && bytes>prefs.getInt("limit",512)*MIB) throw new InterruptedException();
            if (folder.getUsableSpace()<2*bytes+32*MIB) throw new IOException();
            for (int id:ids) {
                check(auto);
                if (auto) queuedFile=id;
                JSONObject local;
                try {
                    check(auto);
                    local=tg.call("downloadFile","file_id",id,"priority",auto?1:20,"synchronous",true).getJSONObject("local");
                } catch (InterruptedException e) {
                    tg.send("cancelDownloadFile","file_id",id,"only_if_pending",false);
                    throw e;
                } finally { if (auto) queuedFile=0; }
                if (!local.optBoolean("is_downloading_completed")) throw new IOException();
                parts.add(new File(local.getString("path")));
            }
            check(auto);
            Chapter.join(parts,temp);
            try (ZipFile zip=new ZipFile(temp)) { Chapter.pages(zip); }
            synchronized(this) {
                check(auto);
                if (!target.exists() && !temp.renameTo(target)) throw new IOException();
                trim(false);
            }
            return target;
        } finally {
            temp.delete();
            for (int i=0;i<parts.size();i++) tg.send("deleteFile","file_id",ids.get(i));
        }
    }
}
