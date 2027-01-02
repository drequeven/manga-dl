package dev.g000sha256.tdl.internal;

import android.app.Activity;
import org.json.*;
import java.io.*;
import java.util.concurrent.*;

// Offline fixture for the separate smoke application only.
public class JsonClient {
    final BlockingQueue<String> queue = new LinkedBlockingQueue<>();
    static File dir;
    static int newest = 6;
    public static long started;
    public static void prepare(Activity context) {
        dir = context.getFilesDir();
        context.getSharedPreferences("reader",0).edit().putBoolean("updates",false).apply();
        try (java.util.zip.ZipInputStream zip=new java.util.zip.ZipInputStream(context.getAssets().open("fixture.cbz"))) {
            while (zip.getNextEntry()!=null) {
                android.graphics.Bitmap b=android.graphics.BitmapFactory.decodeStream(zip);
                if (b==null) continue;
                try (OutputStream file=new FileOutputStream(new File(dir,"photo"))) {
                    android.graphics.Bitmap.createScaledBitmap(b,200,300,true)
                        .compress(android.graphics.Bitmap.CompressFormat.JPEG,82,file);
                }
                break;
            }
        } catch (Exception e) { throw new AssertionError(e); }
        try (InputStream in = context.getAssets().open("fixture.cbz");
             OutputStream a = new FileOutputStream(new File(dir,"1"));
             OutputStream b = new FileOutputStream(new File(dir,"2"))) {
            byte[] block = new byte[8192];
            int n = in.read(block);
            a.write(block,0,n);
            while ((n = in.read(block)) > 0) b.write(block,0,n);
        } catch (Exception e) { throw new AssertionError(e); }
    }
    public int createClientId() { return 1; }
    public String execute(String s) { return null; }
    public String receive(double t) {
        try { return queue.take(); } catch (InterruptedException e) { return null; }
    }
    public void send(int id,String text) {
        try {
            JSONObject q = new JSONObject(text);
            JSONObject r = new JSONObject();
            switch (q.getString("@type")) {
                case "getOption":
                    queue.add("{'@type':'updateNewChat',chat:{id:-123,title:'Biblioteca',type:{'@type':'chatTypeSupergroup'}}}");
                    queue.add("{'@type':'updateNewChat',chat:{id:-456,title:'Histórico',type:{'@type':'chatTypeSupergroup'}}}");
                    queue.add("{'@type':'updateAuthorizationState',authorization_state:{'@type':'authorizationStateReady'}}");
                    break;
                case "loadChats": r.put("@type","error").put("code",404); break;
                case "getChats": r.put("chat_ids",new JSONArray("[-123,-456]")); break;
                case "getMessageLocally": r.put("@type","error").put("code",404); break;
                case "searchChatMessages":
                    JSONObject contentPhoto=new JSONObject("{'@type':'messagePhoto',photo:{sizes:[{width:200,height:300,photo:{id:777}}]}}");
                    contentPhoto.put("caption",new JSONObject().put("text","#MangaDLCapa\nAurora"));
                    r.put("messages",new JSONArray().put(new JSONObject("{id:999,topic_id:{forum_topic_id:41}}")
                        .put("content",contentPhoto)));
                    break;
                case "getForumTopics":
                    if (q.getLong("chat_id")==-456) { r.put("@type","error").put("code",400); break; }
                    r.put("topics",new JSONArray("[{info:{name:'Aurora',forum_topic_id:41}},{info:{name:'Brisa',forum_topic_id:42}},{info:{name:'Cidade Lunar',forum_topic_id:43}},{info:{name:'O último trem',forum_topic_id:44}}]"));
                    break;
                case "getChatHistory":
                    int cursor = q.getInt("from_message_id");
                    android.util.Log.i("ReaderFixture","group cursor="+cursor);
                    if (cursor == 0) {
                        started = android.os.SystemClock.elapsedRealtime();
                        cursor = 15001;
                    }
                    Thread.sleep(35);
                    JSONArray history = new JSONArray();
                    for (int n=cursor-1; n>0 && history.length()<100; n--) {
                        JSONObject doc = new JSONObject().put("file_name","Volume "+((n+1)/2)+".cbz")
                            .put("document",new JSONObject().put("id",n));
                        JSONObject content = new JSONObject().put("@type","messageDocument").put("document",doc)
                            .put("caption",new JSONObject().put("text",""));
                        history.put(new JSONObject().put("id",n).put("content",content)
                            .put("topic_id",new JSONObject().put("forum_topic_id",31+n%2)));
                    }
                    r.put("messages",history);
                    break;
                case "getForumTopicHistory":
                    android.util.Log.i("ReaderFixture","cursor="+q.getLong("from_message_id"));
                    JSONArray messages = new JSONArray();
                    int topic = q.getInt("forum_topic_id");
                    if (q.getLong("from_message_id") == 0) {
                    messages.put(new JSONObject("{id:99999,topic_id:{forum_topic_id:99},content:{'@type':'messageDocument',document:{file_name:'Outro.cbz',document:{id:999}},caption:{text:''}}}"));
                    for (int chapter=topic==41?newest:3;chapter>=1;chapter--) for (int i=2;i>=1;i--) {
                        String name = "0"+chapter+".cbz";
                        JSONObject doc = new JSONObject().put("file_name",name+".part0"+i)
                            .put("document",new JSONObject().put("id",topic*100+chapter*10+i));
                        JSONObject content = new JSONObject().put("@type","messageDocument").put("document",doc)
                            .put("caption",new JSONObject().put("text","Parte "+i+"/2 de "+name));
                        messages.put(new JSONObject().put("id",topic*100+chapter*10+i).put("content",content)
                            .put("topic_id",new JSONObject().put("forum_topic_id",topic)));
                    }
                    if (topic==41) newest=7;
                    }
                    r.put("messages",messages); break;
                case "cancelDownloadFile": case "deleteFile": case "optimizeStorage": break;
                case "getMessages":
                    JSONArray ids=q.getJSONArray("message_ids"), docs=new JSONArray();
                    for (int i=0;i<ids.length();i++) {
                        int mid=ids.getInt(i);
                        JSONObject doc=new JSONObject().put("document",new JSONObject().put("id",mid));
                        docs.put(new JSONObject().put("id",mid).put("content",new JSONObject().put("document",doc)));
                    }
                    r.put("messages",docs);
                    break;
                case "downloadFile":
                    android.util.Log.i("ReaderFixture","file="+q.getInt("file_id")+" priority="+q.getInt("priority"));
                    r.put("local",new JSONObject().put("is_downloading_completed",true)
                        .put("path",new File(dir,q.getInt("file_id")==777?"photo":String.valueOf(q.getInt("file_id")%10)).getPath())); break;
                default: throw new AssertionError(text);
            }
            queue.add(r.put("@extra",q.optInt("@extra")).toString());
        } catch (Exception e) { throw new AssertionError(e); }
    }
}
