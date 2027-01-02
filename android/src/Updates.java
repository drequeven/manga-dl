package local.mangadl.reader;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.widget.Toast;
import org.json.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.HttpsURLConnection;

final class Updates {
    private static final String REPO="drequeven/manga-dl";
    private static final String API="https://api.github.com/repos/"+REPO+"/releases/latest";
    private final Main page;
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private volatile boolean busy;
    private File pending;

    Updates(Main page) {
        this.page=page;
        File cached=new File(page.getCacheDir(),"update.apk");
        if (cached.exists()) io.submit(()->{
            try { verify(page,cached); }
            catch(Exception alreadyInstalled) { cached.delete(); }
        });
    }
    void close() { io.shutdownNow(); }

    private static HttpsURLConnection connect(String link) throws IOException {
        for (int i=0;i<6;i++) {
            URL url=new URL(link);
            String host=url.getHost();
            if (!"https".equals(url.getProtocol()) || url.getUserInfo()!=null ||
                    !(host.equals("api.github.com") || host.equals("github.com") ||
                      host.endsWith(".githubusercontent.com"))) throw new IOException();
            HttpsURLConnection c=(HttpsURLConnection)url.openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent","MangaDL-Android");
            int code=c.getResponseCode();
            if (code==200) return c;
            String next=c.getHeaderField("Location");
            c.disconnect();
            if (code==404) throw new FileNotFoundException();
            if (code<300 || code>=400 || next==null) throw new IOException();
            link=new URL(url,next).toString();
        }
        throw new IOException();
    }

    private static long fetch(String url,OutputStream out,long limit) throws IOException {
        HttpsURLConnection connection=connect(url);
        try (InputStream in=connection.getInputStream()) {
            byte[] buf=new byte[65536];
            long size=0;
            for(int n;(n=in.read(buf))!=-1;) {
                size+=n;
                if (Thread.currentThread().isInterrupted() || size>limit) throw new IOException();
                out.write(buf,0,n);
            }
            return size;
        } finally { connection.disconnect(); }
    }

    static int compare(String tag,String installed) {
        String[] a=tag.replaceFirst("^(android-)?v?","").split("\\.");
        String[] b=installed.split("\\.");
        for(int i=0;i<Math.max(a.length,b.length);i++) {
            int cmp=Integer.compare(i<a.length?Integer.parseInt(a[i]):0,i<b.length?Integer.parseInt(b[i]):0);
            if (cmp!=0) return cmp;
        }
        return 0;
    }
    private void ui(Runnable action) {
        page.runOnUiThread(()->{ if(!page.isDestroyed()&&!page.isFinishing()) action.run(); });
    }
    private void say(String message) {
        ui(()->Toast.makeText(page,message,Toast.LENGTH_LONG).show());
    }
    void check(boolean manual) {
        if (busy) { if(manual) say("Já existe uma consulta ou download em andamento."); return; }
        if (!manual && (!page.prefs.getBoolean("updates",true) ||
                System.currentTimeMillis()-page.prefs.getLong("checked",0)<86400000L)) return;
        busy=true;
        if (manual) say("Consultando o GitHub…");
        io.submit(()->{
            try {
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                fetch(API,bytes,2*1024*1024);
                JSONObject release=new JSONObject(bytes.toString("UTF-8"));
                String tag=release.getString("tag_name");
                String current=page.getPackageManager().getPackageInfo(page.getPackageName(),0).versionName;
                if (!tag.matches("(android-)?v?[0-9]+(\\.[0-9]+){1,3}")) throw new FileNotFoundException();
                if (compare(tag,current)<=0) {
                    if (manual) say("Versão "+current+" atualizada.");
                    return;
                }
                JSONArray assets=release.getJSONArray("assets");
                for (int i=0;i<assets.length();i++) {
                    JSONObject asset=assets.getJSONObject(i);
                    String link=asset.optString("browser_download_url");
                    if (!link.equals("https://github.com/"+REPO+"/releases/download/"+tag+"/MangaDL.apk")) continue;
                    long size=asset.getLong("size");
                    if (size<=0 || size>150L*1024*1024) throw new IOException();
                    ui(()->new AlertDialog.Builder(page).setTitle("Manga DL "+tag)
                        .setMessage("Versão instalada "+current+"\nBaixar "+Downloads.mb(size)+" do GitHub e abrir o instalador?")
                        .setPositiveButton("Baixar",(d,w)->download(link,size))
                        .setNegativeButton("Agora não",null).show());
                    return;
                }
                throw new FileNotFoundException();
            } catch (FileNotFoundException e) {
                if (manual) say("Ainda não há APK disponível na última versão do GitHub.");
            } catch (Exception e) {
                if (manual) say("Não foi possível consultar o GitHub. Tente novamente.");
            } finally {
                page.prefs.edit().putLong("checked",System.currentTimeMillis()).apply();
                busy=false;
            }
        });
    }

    private void download(String link,long size) {
        if (busy) return;
        busy=true;
        ProgressDialog dialog=new ProgressDialog(page);
        dialog.setMessage("Baixando e verificando o APK…");
        dialog.setCancelable(false);
        dialog.show();
        io.submit(()->{
            File temp=new File(page.getCacheDir(),"update.part");
            File apk=new File(page.getCacheDir(),"update.apk");
            try {
                try (FileOutputStream out=new FileOutputStream(temp)) {
                    if(fetch(link,out,size)!=size) throw new IOException();
                }
                if (!temp.renameTo(apk)) throw new IOException();
                verify(page,apk);
                ui(()->install(apk));
            } catch(Exception e) {
                temp.delete();
                apk.delete();
                say("Atualização recusada. Verifique a conexão, a versão e a assinatura.");
            } finally {
                busy=false;
                ui(dialog::dismiss);
            }
        });
    }

    static void verify(Context context,File apk) throws Exception {
        PackageManager pm=context.getPackageManager();
        int flags=Build.VERSION.SDK_INT>=28?PackageManager.GET_SIGNING_CERTIFICATES:PackageManager.GET_SIGNATURES;
        PackageInfo installed=pm.getPackageInfo(context.getPackageName(),flags);
        PackageInfo next=pm.getPackageArchiveInfo(apk.getPath(),flags);
        if (next==null || !installed.packageName.equals(next.packageName) ||
                (Build.VERSION.SDK_INT>=28 ? next.getLongVersionCode()<=installed.getLongVersionCode()
                    : next.versionCode<=installed.versionCode)) throw new IOException();
        Signature[] old=Build.VERSION.SDK_INT>=28 ? installed.signingInfo.getApkContentsSigners() : installed.signatures;
        Signature[] fresh=Build.VERSION.SDK_INT>=28 ? next.signingInfo.getApkContentsSigners() : next.signatures;
        if (old==null || old.length==0 || !Arrays.equals(old,fresh)) throw new IOException();
    }

    void resume() {
        if (pending==null) return;
        File apk=pending;
        pending=null;
        if (page.getPackageManager().canRequestPackageInstalls()) install(apk);
        else say("Permissão não concedida. Sua versão continua instalada.");
    }
    private void install(File apk) {
        try {
            if (!page.getPackageManager().canRequestPackageInstalls()) {
                new AlertDialog.Builder(page).setTitle("Permitir atualização")
                    .setMessage("Autorize o Manga DL a instalar aplicativos desta fonte e volte para confirmar a atualização.")
                    .setPositiveButton("Abrir ajustes",(d,w)->{
                        pending=apk;
                        try { page.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:"+page.getPackageName()))); }
                        catch(ActivityNotFoundException e) { pending=null; say("Ajustes indisponíveis."); }
                    }).setNegativeButton("Cancelar",null).show();
                return;
            }
            Uri uri=Uri.parse("content://"+page.getPackageName()+".updates/update.apk");
            page.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch(RuntimeException e) { say("Não foi possível abrir o instalador do Android."); }
    }
}
