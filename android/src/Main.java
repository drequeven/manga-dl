package local.mangadl.reader;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.text.*;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import static local.mangadl.reader.Telegram.obj;

public class Main extends Activity {
    final Telegram tg = Telegram.instance;
    final ExecutorService work = Executors.newSingleThreadExecutor();
    final ExecutorService preload = Executors.newSingleThreadExecutor();
    Future<?> background;
    SharedPreferences prefs;
    LinearLayout root;
    TextView status;
    Runnable back;
    volatile int generation;
    Future<?> task;
    Covers covers;
    Updates updates;
    Library db;
    Downloads downloads;
    long fallbackChat;
    final int mint = 0xffaa97ff, dark = 0xff0f1117, panel = 0xff181b24;
    interface Job { void run(int token) throws Exception; }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        covers = new Covers(this);
        updates = new Updates(this);
        prefs = getSharedPreferences("reader", MODE_PRIVATE);
        db=new Library(getApplicationContext());
        downloads=new Downloads(this,prefs,db);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(dark);
        root.setOnApplyWindowInsetsListener((v,i) -> {
            int p = dp(16);
            v.setPadding(p, i.getSystemWindowInsetTop()+p, p, i.getSystemWindowInsetBottom()+dp(8));
            return i;
        });
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, () -> {
                if (back != null) back.run(); else finish();
            });
        }
        tg.changed = update -> runOnUiThread(() -> {
            if (!isDestroyed()) auth(update,false);
        });
        auth();
    }

    @Override protected void onResume() {
        super.onResume();
        updates.resume();
    }

    @Override protected void onDestroy() {
        generation++;
        tg.changed = null;
        work.shutdownNow();
        preload.shutdownNow();
        downloads.close();
        new Thread(()->{
            try {
                work.awaitTermination(1,TimeUnit.DAYS);
                preload.awaitTermination(1,TimeUnit.DAYS);
                db.close();
            } catch(InterruptedException ignored) {}
        }).start();
        covers.close();
        updates.close();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (back != null) back.run(); else super.onBackPressed();
    }

    int dp(int n) { return Math.round(getResources().getDisplayMetrics().density*n); }
    TextView label(String s, int size, int color) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setPadding(0,dp(5),0,dp(6));
        v.setMaxLines(2);
        v.setEllipsize(TextUtils.TruncateAt.END);
        root.addView(v);
        return v;
    }
    void screen(String title, Runnable previous) {
        generation++;
        if (task != null) task.cancel(true);
        if (background != null) background.cancel(true);
        downloads.cancel();
        downloads.active="";
        task = null;
        back = previous;
        root.removeAllViews();
        TextView brand = label(previous == null ? "MANGA  DL    /    TELEGRAM" : "‹   VOLTAR", 13, mint);
        brand.setLetterSpacing(.12f);
        if (back != null) brand.setOnClickListener(v -> onBackPressed());
        label(title, 24, Color.WHITE).setTypeface(Typeface.DEFAULT_BOLD);
        status = label("", 14, 0xffb7c7d7);
        status.setMaxLines(4);
    }
    EditText field(String hint, int input) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine();
        e.setInputType(input);
        e.setTextSize(16);
        e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        root.addView(e);
        return e;
    }
    Button button(LinearLayout parent, String name, Runnable click) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(name);
        b.setTextColor(dark);
        b.setTextSize(15);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(mint);
        bg.setCornerRadius(dp(14));
        b.setBackground(bg);
        b.setOnClickListener(v -> click.run());
        boolean column=parent.getOrientation()==LinearLayout.VERTICAL;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(column ? -1 : 0, dp(48), column ? 0 : 1);
        lp.setMargins(dp(2),dp(6),dp(2),dp(4));
        parent.addView(b, lp);
        return b;
    }
    LinearLayout row() {
        LinearLayout bar = new LinearLayout(this);
        root.addView(bar);
        return bar;
    }
    void ui(int token, Runnable action) {
        runOnUiThread(() -> { if (generation == token && !isDestroyed()) action.run(); });
    }
    void run(String message, Job job) {
        if (task != null && !task.isDone()) return;
        int token = generation;
        status.setText(message);
        task = work.submit(() -> {
            try { job.run(token); }
            catch (Exception e) {
                String error = e instanceof Telegram.Failure ? "Telegram • " + e.getMessage()
                    : e instanceof IOException ? "Não foi possível abrir o arquivo. Confira o espaço livre e o formato."
                    : "Falha ao conectar. Confira a internet e tente novamente.";
                ui(token, () -> status.setText(error));
            }
        });
    }

    void auth() {
        auth(tg.auth,false);
    }

    void auth(JSONObject state,boolean edit) {
        String stage = state == null ? "" : state.optString("@type");
        if ("authorizationStateReady".equals(stage)) { groups(); return; }
        screen("Conectar ao Telegram", null);
        int secret = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        String method, key, hint;
        int input = InputType.TYPE_CLASS_TEXT;
        switch (stage) {
            case "authorizationStateWaitTdlibParameters":
                status.setText("Use os dados do seu aplicativo em my.telegram.org/apps. Eles ficam neste aparelho.");
                int saved = prefs.getInt("id",0);
                if (!edit && saved > 0) {
                    String stored = prefs.getString("hash","");
                    button(root,"Tentar novamente", () -> setup(saved,stored));
                    button(root,"Alterar dados do aplicativo", () -> auth(state,true));
                    setup(saved,stored);
                    return;
                }
                EditText id = field("API ID", InputType.TYPE_CLASS_NUMBER);
                EditText hash = field("API hash", secret);
                button(root, "Continuar", () -> {
                    String value = hash.getText().toString().trim();
                    try {
                        int num = Integer.parseInt(id.getText().toString());
                        if (num <= 0 || !value.matches("[a-fA-F0-9]{32}")) throw new NumberFormatException();
                        setup(num, value);
                    } catch (NumberFormatException e) { status.setText("Confira o ID e os 32 caracteres do hash."); }
                });
                return;
            case "authorizationStateWaitPhoneNumber":
                method = "setAuthenticationPhoneNumber"; key = "phone_number"; hint = "Telefone com +55 e DDD"; input = InputType.TYPE_CLASS_PHONE; break;
            case "authorizationStateWaitCode":
                method = "checkAuthenticationCode"; key = "code"; hint = "Código do Telegram"; input = secret; break;
            case "authorizationStateWaitPassword":
                method = "checkAuthenticationPassword"; key = "password"; hint = "Senha de duas etapas"; input = secret; break;
            case "authorizationStateWaitEmailAddress":
                method = "setAuthenticationEmailAddress"; key = "email_address"; hint = "E-mail de acesso"; break;
            case "authorizationStateWaitEmailCode":
                method = "checkAuthenticationEmailCode"; key = "code"; hint = "Código do e-mail"; input = secret; break;
            case "authorizationStateLoggingOut":
                fallbackChat=0;
                work.submit(downloads::erase);
                covers.clear();
                prefs.edit().clear().apply();
                status.setText("Sessão encerrada."); return;
            case "authorizationStateClosed": case "authorizationStateClosing": case "":
                status.setText("Aguarde…"); return;
            default:
                status.setText("Esta etapa de acesso não é suportada. Use uma conta existente.");
                resetButton(); return;
        }
        status.setText("Entre com a conta que participa do grupo.");
        EditText value = field(hint,input);
        button(root,"Entrar", () -> {
            String s = value.getText().toString();
            if (s.isEmpty()) return;
            run("Verificando…", token -> tg.call(method, key,
                method.equals("checkAuthenticationEmailCode") ? obj("emailAddressAuthenticationCode","code",s) : s));
        });
        resetButton();
    }

    void setup(int id, String hash) {
        run("Iniciando o Telegram…", token -> {
            try {
                prefs.edit().putInt("id",id).putString("hash",hash).commit();
                tg.call("setTdlibParameters", "database_directory", new File(getFilesDir(),"td").getPath(),
                    "files_directory", new File(getCacheDir(),"td").getPath(),
                    "use_file_database",true,"use_chat_info_database",true,"use_message_database",true,
                    "api_id",id,"api_hash",hash,"system_language_code","pt","device_model",Build.MODEL,
                    "system_version",Build.VERSION.RELEASE,"application_version","0.5.0");
            } catch (Telegram.Failure e) {
                ui(token, () -> status.setText("Não foi possível iniciar. Tente novamente ou confira os dados do aplicativo."));
            }
        });
    }
    void resetButton() {
        resetButton(root);
    }
    void resetButton(LinearLayout parent) {
        button(parent,"Sair e limpar acesso", () -> new AlertDialog.Builder(this)
            .setMessage("Encerrar a sessão e apagar os favoritos offline, o índice, os capítulos e o progresso local?")
            .setPositiveButton("Sair", (d,w) -> {
                screen("Saindo", null);
                run("Encerrando sessão…", token -> {
                    try { tg.call("logOut"); }
                    catch (Telegram.Failure e) { ui(token,this::auth); }
                });
            }).setNegativeButton("Cancelar",null).show());
    }

    static final class Item {
        final String title;
        final Runnable open;
        Item(String title, Runnable open) { this.title = title; this.open = open; }
        @Override public String toString() { return title; }
    }
    final class Results {
        List<Item> items = Collections.emptyList();
        EditText query = field("Pesquisar…", InputType.TYPE_CLASS_TEXT);
        ListView view = new ListView(Main.this);
        ArrayAdapter<Item> adapter = new ArrayAdapter<Item>(Main.this, android.R.layout.simple_list_item_1, new ArrayList<>()) {
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                TextView line = (TextView)super.getView(position,recycled,parent);
                line.setTextSize(16);
                line.setPadding(dp(12),dp(14),dp(12),dp(14));
                line.setBackgroundColor(panel);
                return line;
            }
        };
        Results() {
            view.setAdapter(adapter);
            view.setDividerHeight(dp(3));
            view.setOnItemClickListener((p,v,index,id) -> adapter.getItem(index).open.run());
            query.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s,int i,int n,int a) {}
                public void onTextChanged(CharSequence s,int i,int b,int n) {}
                public void afterTextChanged(Editable s) {
                    filter();
                }
            });
            root.addView(view,new LinearLayout.LayoutParams(-1,0,1));
        }
        void filter() {
            String term = query.getText().toString().toLowerCase(Locale.ROOT);
            adapter.setNotifyOnChange(false);
            adapter.clear();
            if (term.isEmpty()) adapter.addAll(items);
            else for (Item item : items) if (item.title.toLowerCase(Locale.ROOT).contains(term)) adapter.add(item);
            adapter.notifyDataSetChanged();
        }
        void update(List<Item> rows, String unit) {
            int first = view.getFirstVisiblePosition();
            View top = view.getChildAt(0);
            String anchor = first > 0 && first < adapter.getCount() ? adapter.getItem(first).title : null;
            int y = top == null ? 0 : top.getTop();
            items = rows;
            filter();
            if (anchor != null) for (int i=0; i<adapter.getCount(); i++) {
                if (anchor.equals(adapter.getItem(i).title)) { view.setSelectionFromTop(i,y); break; }
            }
            status.setText(rows.isEmpty() ? "Nenhum resultado." : rows.size()+" "+unit);
        }
    }

    void tabs(int current) {
        LinearLayout bar=row();
        String[] titles={"Grupos","Offline","Ajustes"};
        Runnable[] actions={this::groups,this::offline,()->settings(this::groups)};
        for (int i=0;i<3;i++) {
            Button b=button(bar,titles[i],actions[i]);
            if (i!=current) { b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(panel)); b.setTextColor(Color.WHITE); }
        }
    }

    void favoriteButton(LinearLayout bar,File file,String key,Chapter c) {
        Button pin=button(bar,"☆  Salvar offline",()->{});
        String path=file.getName();
        boolean saved=prefs.getBoolean("pin:"+path,false);
        if (saved) pin.setText("★  Favorito offline");
        pin.setOnClickListener(v->{
            boolean remove=prefs.getBoolean("pin:"+path,false);
            Runnable change=()->{
                pin.setEnabled(false);
                int token=generation;
                work.submit(()->{
                    if (remove) db.unpin(path); else db.pin(path,key,c.name);
                    prefs.edit().putBoolean("pin:"+path,!remove).apply();
                    ui(token,()->{
                        pin.setEnabled(true);
                        pin.setText(remove?"☆  Salvar offline":"★  Favorito offline");
                    });
                });
            };
            if (!remove) change.run();
            else new AlertDialog.Builder(this).setMessage("Remover dos favoritos? A limpeza automática poderá apagar este capítulo.")
                .setPositiveButton("Remover",(d,w)->change.run()).setNegativeButton("Cancelar",null).show();
        });
    }

    void offline() {
        screen("Favoritos offline",this::groups);
        tabs(1);
        Results results=new Results();
        run("Consultando arquivos…",token->{
            List<Item> rows=new ArrayList<>();
            for (String[] entry:db.favorites()) {
                File file=new File(downloads.folder,entry[0]);
                if (!file.isFile()) continue;
                String[] ids=entry[0].replace(".cbz","").split("_");
                String key=ids[0]+"/"+ids[1];
                Chapter c=new Chapter(entry[2],Long.parseLong(ids[2]),1);
                rows.add(new Item(entry[1]+" • "+entry[2]+"  ·  "+Downloads.mb(file.length()),()->{
                    screen(c.name,this::offline);
                    downloads.active=file.getName();
                    run("Abrindo arquivo local…",request->{
                        try (ZipFile zip=new ZipFile(file)) {
                            List<ZipEntry> pages=Chapter.pages(zip);
                            ui(request,()->read(file,pages,key,c,this::offline,this::offline,false));
                        }
                    });
                }));
            }
            ui(token,()->{
                results.update(rows,"capítulos salvos");
                if (rows.isEmpty()) status.setText("Abra um capítulo e toque em ☆ Salvar offline.");
            });
        });
    }

    void toggle(LinearLayout box,String title,String key,boolean initial) {
        Switch control=new Switch(this);
        control.setText(title);
        control.setTextSize(16);
        control.setMinHeight(dp(52));
        control.setChecked(prefs.getBoolean(key,initial));
        control.setOnCheckedChangeListener((v,on)->prefs.edit().putBoolean(key,on).apply());
        box.addView(control);
    }

    void choose(LinearLayout box,String title,String key,int initial,int[] values,String suffix) {
        TextView line=new TextView(this);
        line.setTextColor(Color.WHITE);
        line.setTextSize(16);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinHeight(dp(52));
        String[] labels=new String[values.length];
        for (int i=0;i<values.length;i++) labels[i]=values[i]==0?"Nunca":values[i]+(values[i]==1 && key.equals("days")?" dia":suffix);
        Runnable update=()->{
            for (int i=0;i<values.length;i++) if (prefs.getInt(key,initial)==values[i])
                line.setText(title+"   •   "+labels[i]+"   ▾");
        };
        update.run();
        line.setOnClickListener(v->new AlertDialog.Builder(this).setTitle(title).setItems(labels,(dialog,index)->{
            prefs.edit().putInt(key,values[index]).apply();
            update.run();
            if (key.equals("limit") || key.equals("days")) usage(false,false);
        }).show());
        box.addView(line);
    }

    void usage(boolean clear,boolean reset) {
        int token=generation;
        status.setText("Calculando espaço…");
        work.submit(()->{
            if (reset) db.reset(false);
            long temporary=downloads.trim(clear);
            long pinned=Downloads.size(downloads.folder)-temporary;
            long index=getDatabasePath("library.db").length();
            long art=Downloads.size(new File(getCacheDir(),"topic-covers"));
            long transfer=Downloads.size(new File(getCacheDir(),"td"));
            String text="Temporários "+Downloads.mb(temporary)+"   •   Offline "+Downloads.mb(pinned)
                +"\nÍndice "+Downloads.mb(index)+"   •   Capas "+Downloads.mb(art)
                +"\nTelegram (arquivos) "+Downloads.mb(transfer);
            ui(token,()->status.setText(text));
        });
    }

    void settings(Runnable previous) {
        screen("Configurações",previous);
        tabs(2);
        status.setMaxLines(6);
        ScrollView scroll=new ScrollView(this);
        LinearLayout box=new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(box);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        button(box,"Verificar atualizações  ·  v0.5.0",()->updates.check(true));
        toggle(box,"Consultar o GitHub diariamente","updates",true);
        toggle(box,"Leitura vertical • Webtoon","webtoon",true);
        toggle(box,"Buscar capas no Telegram","artwork",true);
        choose(box,"Limite de temporários","limit",512,new int[]{64,128,256,512,1024,2048,4096,8192}," MiB");
        choose(box,"Limpar após","days",30,new int[]{1,3,7,14,30,60,90,0}," dias");
        toggle(box,"Sincronizar ao abrir","sync",true);
        toggle(box,"Pré-carregar capítulos","preload",false);
        toggle(box,"Pré-carregar só no Wi-Fi","wifi",true);
        choose(box,"Capítulos adiantados","ahead",4,new int[]{1,2,3,4,5,6,8,10},"");
        TextView note=new TextView(this);
        note.setText("O limite vale para capítulos temporários. Favoritos e o capítulo aberto ficam protegidos. O Telegram pode usar espaço extra durante a transferência.");
        note.setPadding(0,dp(12),0,dp(12));
        box.addView(note);
        button(box,"Limpar temporários",()->new AlertDialog.Builder(this)
            .setMessage("Apagar capítulos temporários e limpar os downloads locais do Telegram deste app? Os favoritos serão mantidos.")
            .setPositiveButton("Limpar",(d,w)->{
                work.submit(()->{
                    try { tg.call("optimizeStorage","size",0,"ttl",0,"count",0,"immunity_delay",0,
                        "file_types",new JSONArray().put(obj("fileTypeDocument"))); }
                    catch(Exception ignored) {}
                });
                usage(true,false);
            }).setNegativeButton("Cancelar",null).show());
        button(box,"Limpar capas",()->covers.clear(()->runOnUiThread(()->{
            if (scroll.isAttachedToWindow()) usage(false,false);
        })));
        button(box,"Recriar índice",()->new AlertDialog.Builder(this)
            .setMessage("Apagar o índice local? Os tópicos serão indexados ao abrir novamente. O progresso e os favoritos serão mantidos.")
            .setPositiveButton("Recriar",(d,w)->usage(false,true)).setNegativeButton("Cancelar",null).show());
        resetButton(box);
        usage(false,false);
    }

    void groups() {
        screen("Minha biblioteca",null);
        updates.check(false);
        tabs(0);
        Results results = new Results();
        run("Buscando seus grupos…", token -> {
            downloads.trim(false);
            Map<Long,String> cached=db.groups();
            if (!cached.isEmpty()) {
                List<Item> local=new ArrayList<>();
                cached.forEach((id,title)->local.add(new Item(title,()->topics(id,title))));
                ui(token,()->results.update(local,"grupos salvos"));
            }
            Set<Long> ids = new LinkedHashSet<>();
            for (String type : new String[]{"chatListMain","chatListArchive"}) {
                JSONObject category = obj(type);
                int limit = 100;
                while (generation == token) {
                    boolean done = false;
                    try { tg.call("loadChats","chat_list",category,"limit",100); }
                    catch (Telegram.Failure e) { if (e.code != 404) throw e; done = true; }
                    JSONArray chats = tg.call("getChats","chat_list",category,"limit",limit).getJSONArray("chat_ids");
                    for (int i=0; i<chats.length(); i++) ids.add(chats.getLong(i));
                    List<Item> choices = new ArrayList<>();
                    for (long id : ids) {
                        String title = tg.groups.get(id);
                        if (title != null) {
                            if (!title.equals(cached.put(id,title))) db.remember(id,title);
                            choices.add(new Item(title, () -> topics(id,title)));
                        }
                    }
                    ui(token, () -> results.update(choices,"grupos e canais"));
                    if (done && chats.length()<limit) break;
                    limit += 100;
                }
            }
        });
    }

    static final class TopicList {
        final Map<Integer,String> names = new HashMap<>();
        boolean complete;
    }

    void topics(long chat, String title) {
        topics(chat,title,new TopicList());
    }

    void topics(long chat, String title,TopicList list) {
        screen(title,this::groups);
        Map<Integer,String> names = list.names;
        Runnable here = () -> topics(chat,title,list);
        Gallery gallery = new Gallery(this,chat,id -> history(chat,id,names.get(id),here));
        if (!names.isEmpty()) gallery.update(names);
        if (list.complete) return;
        run("Consultando tópicos…", token -> {
            Map<Integer,String> local=db.topics(chat);
            if (!local.isEmpty()) {
                ui(token,()->{names.putAll(local); gallery.update(local);});
                if (!prefs.getBoolean("sync",true)) { ui(token,()->list.complete=true); return; }
            }
            long message = 0;
            int date = 0, offset = 0;
            Set<Integer> seen = new HashSet<>();
            while (generation == token) {
                JSONObject reply;
                try {
                    reply = tg.call("getForumTopics","chat_id",chat,"query","","offset_date",date,
                        "offset_message_id",message,"offset_forum_topic_id",offset,"limit",100);
                } catch (Telegram.Failure e) {
                    if (e.code != 400 || !seen.isEmpty()) throw e;
                    break;
                }
                JSONArray entries = reply.getJSONArray("topics");
                Map<Integer,String> batch = new HashMap<>();
                for (int i=0; i<entries.length(); i++) {
                    JSONObject entry = entries.getJSONObject(i);
                    JSONObject info = entry.getJSONObject("info");
                    int id = info.getInt("forum_topic_id");
                    if (id<=0 || !seen.add(id)) continue;
                    batch.put(id,info.getString("name"));
                    JSONObject last = entry.optJSONObject("last_message");
                    if (last!=null && (topicOf(last)==0 || topicOf(last)==id))
                        cachedCover(last,chat+"/"+id,() -> ui(token,gallery::notifyDataSetChanged));
                }
                if (batch.isEmpty()) break;
                db.names(chat,batch);
                ui(token, () -> { names.putAll(batch); gallery.update(batch); });
                message = reply.optLong("next_offset_message_id");
                date = reply.optInt("next_offset_date");
                offset = reply.optInt("next_offset_forum_topic_id");
                if (offset == 0 && date == 0 && message == 0) break;
            }
            if (seen.isEmpty()) {
                fallbackChat=chat;
                discover(chat,title,token,names,gallery);
            }
            ui(token, () -> list.complete = true);
            if (prefs.getBoolean("artwork",true) && generation==token)
                gallery.findPhotos(token);
            for (int id : seen) {
                if (generation!=token) return;
                String key = chat+"/"+id;
                long saved = prefs.getLong(key,0);
                if (saved==0 || covers.exists(key)) continue;
                try {
                    JSONObject cached = tg.call("getMessageLocally","chat_id",chat,"message_id",saved);
                    if (topicOf(cached)==id) cachedCover(cached,key,() -> ui(token,gallery::notifyDataSetChanged));
                } catch (Telegram.Failure ignored) { }
            }
        });
    }

    static int topicOf(JSONObject message) {
        JSONObject topic = message.optJSONObject("topic_id");
        return topic == null ? message.optInt("forum_topic_id") : topic.optInt("forum_topic_id");
    }

    void discover(long chat,String title,int token,Map<Integer,String> names,Gallery gallery) throws Exception {
        sync(chat,-1,token,() -> {
            Map<Integer,String> snapshot = db.topics(chat);
            ui(token, () -> {
                names.putAll(snapshot);
                gallery.update(snapshot);
                if (snapshot.isEmpty()) status.setText("Nenhum CBZ encontrado em "+title);
            });
        });
    }

    // One cursor for each forum topic, or scope -1 for a chat without a topic directory.
    void sync(long chat,int scope,int token,Runnable publish) throws Exception {
        long[] pending=db.pending(chat,scope);
        long old=db.latest(chat,scope), newest=Math.max(old,pending[0]), cursor=pending[1], last=0;
        Map<Integer,String> known=db.topics(chat);
        while (generation==token) {
            JSONObject reply=scope<0 ?
                tg.call("getChatHistory","chat_id",chat,"from_message_id",cursor,"offset",0,"limit",100) :
                tg.call("getForumTopicHistory","chat_id",chat,"forum_topic_id",scope,
                        "from_message_id",cursor,"offset",0,"limit",100);
            JSONArray batch=reply.getJSONArray("messages");
            long before=cursor;
            boolean done=false;
            List<JSONObject> page=new ArrayList<>();
            Map<Integer,String> changed=new HashMap<>();
            for (int i=0;i<batch.length();i++) {
                JSONObject msg=batch.getJSONObject(i);
                long mid=msg.getLong("id");
                if (cursor!=0 && mid>=cursor) continue;
                cursor=mid;
                int id=topicOf(msg);
                if (scope>=0 && id!=0 && id!=scope) continue;
                if (mid<=old) { done=true; break; }
                newest=Math.max(newest,mid);
                JSONObject content=msg.getJSONObject("content");
                String type=content.optString("@type");
                if (scope<0 && type.equals("messageForumTopicCreated") && id>0)
                    changed.put(id,content.optString("name","Tópico "+id));
                if (!type.equals("messageDocument")) continue;
                if (!content.getJSONObject("document").optString("file_name").toLowerCase(Locale.ROOT).contains(".cbz")) continue;
                if (scope<0 && !known.containsKey(id)) changed.putIfAbsent(id,id==0?"Sem tópico":"Tópico "+id);
                page.add(msg);
                String key=chat+"/"+(scope<0?id:scope);
                if (!covers.exists(key)) cachedCover(msg,key,()->{});
            }
            if (generation!=token) return;
            if (!changed.isEmpty()) { db.names(chat,changed); known.putAll(changed); }
            done |= before==cursor;
            if (!done || !page.isEmpty() || newest!=old || pending[1]!=0)
                db.insert(chat,scope,page,newest,cursor,done);
            long now=SystemClock.elapsedRealtime();
            if (done || (!page.isEmpty() && now-last>=1200)) {
                publish.run();
                last=now;
            }
            if (done) {
                if (pending[1]!=0 && generation==token) sync(chat,scope,token,publish);
                return;
            }
        }
    }

    void cachedCover(JSONObject msg,String key,Runnable refresh) {
        JSONObject content = msg.optJSONObject("content");
        if (content==null || !"messageDocument".equals(content.optString("@type"))) return;
        JSONObject doc = content.optJSONObject("document");
        if (doc==null || !doc.optString("file_name").toLowerCase(Locale.ROOT).endsWith(".cbz")) return;
        JSONObject file = doc.optJSONObject("document");
        JSONObject local = file==null ? null : file.optJSONObject("local");
        if (local!=null && local.optBoolean("is_downloading_completed"))
            covers.fromLocal(key,new File(local.optString("path")),refresh);
    }

    void history(long chat,int topic,String name,Runnable previous) {
        history(chat,topic,name,previous,false);
    }

    void history(long chat,int topic,String name,Runnable previous,boolean force) {
        screen(name,previous);
        String key=chat+"/"+topic;
        Runnable here=()->history(chat,topic,name,previous);
        LinearLayout controls=row();
        button(controls,"Atualizar",()->history(chat,topic,name,previous,true));
        button(controls,"Configurações",()->settings(here));
        Button resume=button(root,"Continuar",()->{});
        resume.setVisibility(View.GONE);
        Results results=new Results();
        run("Buscando capítulos…",token->{
            Runnable publish=()->{
                List<Chapter> chapters=db.chapters(chat,topic);
                List<Item> items=new ArrayList<>();
                long saved=prefs.getLong(key,0);
                for(int i=0;i<chapters.size();i++) {
                    int pos=i;
                    Chapter c=chapters.get(i);
                    items.add(new Item(c.name,()->open(key,chapters,pos,here)));
                }
                ui(token,()->{
                    resume.setVisibility(View.GONE);
                    for(int i=0;i<chapters.size();i++) if (chapters.get(i).message==saved) {
                        Item item=items.get(i);
                        resume.setText("Continuar • "+item.title);
                        resume.setOnClickListener(v->item.open.run());
                        resume.setVisibility(View.VISIBLE);
                        break;
                    }
                    results.update(items,"capítulos");
                });
            };
            publish.run();
            int scope=topic==0 || db.latest(chat,-1)>0 || fallbackChat==chat ? -1 : topic;
            if (force || db.latest(chat,scope)==0 || prefs.getBoolean("sync",true))
                sync(chat,scope,token,publish);
        });
    }

    void open(String key, List<Chapter> chapters, int index, Runnable previous) {
        Chapter c = chapters.get(index);
        screen(c.name,previous);
        button(root,"Tentar novamente", () -> open(key,chapters,index,previous));
        run("Abrindo capítulo…", token -> {
            File source=downloads.obtain(key,c,false);
            List<ZipEntry> pages;
            try (ZipFile zip=new ZipFile(source)) { pages=Chapter.pages(zip); }
            if (prefs.getInt(key+"/"+c.message,0)>0) covers.fromLocal(key,source,()->{});
            Runnable next=index+1<chapters.size()?()->open(key,chapters,index+1,previous):previous;
            ui(token,()->{
                read(source,pages,key,c,previous,next,index+1<chapters.size());
                if (prefs.getBoolean("preload",false) && downloads.allowed()) {
                    background=preload.submit(()->{
                        int count=prefs.getInt("ahead",4);
                        try {
                            for(int i=index+1;i<=index+count && i<chapters.size();i++) {
                                downloads.check(true);
                                downloads.obtain(key,chapters.get(i),true);
                            }
                        } catch (Exception ignored) { /* Retry on explicit open. */ }
                    });
                }
            });
        });
    }

    void read(File file,List<ZipEntry> pages,String key,Chapter c,Runnable previous,Runnable next,boolean more) {
        screen(c.name,previous);
        downloads.active=file.getName();
        LinearLayout tools=row();
        favoriteButton(tools,file,key,c);
        boolean vertical=prefs.getBoolean("webtoon",true);
        button(tools,vertical?"Página única":"Webtoon",()->{
            prefs.edit().putBoolean("webtoon",!vertical).apply();
            read(file,pages,key,c,previous,next,more);
        });
        if (vertical) {
            new Webtoon(this,file,pages,key,c,next,more);
            return;
        }
        String saved = key+"/"+c.message;
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(image,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout bar = row();
        class Reader {
            int current = Math.min(pages.size()-1,prefs.getInt(saved,0));
            Button prev, forward;
            void show(int n) {
                if (n < 0) return;
                if (n == pages.size()) { next.run(); return; }
                current = n;
                prev.setEnabled(n > 0);
                prev.setAlpha(n > 0 ? 1 : .45f);
                forward.setText(n+1 == pages.size() ? (more ? "Próximo cap." : "Capítulos") : "Avançar ›");
                int request = ++generation;
                status.setText("Abrindo página "+(n+1)+"…");
                work.submit(() -> {
                    if (generation != request) return;
                    try (ZipFile zip = new ZipFile(file)) {
                        ZipEntry item = zip.getEntry(pages.get(n).getName());
                        BitmapFactory.Options opt = new BitmapFactory.Options();
                        opt.inJustDecodeBounds = true;
                        try (InputStream in = zip.getInputStream(item)) { BitmapFactory.decodeStream(in,null,opt); }
                        opt.inJustDecodeBounds = false;
                        opt.inSampleSize = 1;
                        while ((long)(opt.outWidth/opt.inSampleSize)*(opt.outHeight/opt.inSampleSize) > 5000000 ||
                               Math.max(opt.outHeight,opt.outWidth)/opt.inSampleSize > 4096) opt.inSampleSize *= 2;
                        Bitmap bitmap;
                        try (InputStream in = zip.getInputStream(item)) { bitmap = BitmapFactory.decodeStream(in,null,opt); }
                        if (bitmap == null) throw new IOException();
                        ui(request, () -> {
                            image.setImageBitmap(bitmap);
                            if (n==0) covers.firstPage(key,bitmap);
                            status.setText("Página "+(n+1)+" de "+pages.size());
                            prefs.edit().putLong(key,c.message).putInt(saved,n).remove(saved+"/strip").apply();
                        });
                    } catch (IOException | RuntimeException e) {
                        ui(request, () -> { image.setImageDrawable(null); status.setText("Imagem indisponível neste aparelho."); });
                    }
                });
            }
        }
        Reader reader = new Reader();
        reader.prev = button(bar,"‹ Anterior", () -> reader.show(reader.current-1));
        reader.forward = button(bar,"Avançar ›", () -> reader.show(reader.current+1));
        image.setOnClickListener(v -> reader.show(reader.current+1));
        reader.show(reader.current);
    }
}
