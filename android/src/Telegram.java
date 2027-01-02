package local.mangadl.reader;

import dev.g000sha256.tdl.internal.JsonClient;
import org.json.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

final class Telegram {
    static final Telegram instance = new Telegram();
    private final JsonClient api = new JsonClient();
    private final ConcurrentMap<Integer, CompletableFuture<JSONObject>> waiting = new ConcurrentHashMap<>();
    final ConcurrentMap<Long, String> groups = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();
    private volatile int id;
    volatile JSONObject auth;
    volatile java.util.function.Consumer<JSONObject> changed;

    static JSONObject obj(String type, Object... data) {
        JSONObject json = new JSONObject();
        try {
            json.put("@type", type);
            for (int i = 0; i < data.length; i += 2) json.put((String)data[i], data[i+1]);
        } catch (JSONException e) { throw new IllegalArgumentException(e); }
        return json;
    }

    private Telegram() {
        api.execute(obj("setLogVerbosityLevel", "new_verbosity_level", 0).toString());
        id = api.createClientId();
        new Thread(this::receive, "td-events").start();
        api.send(id, obj("getOption", "name", "version").toString());
    }

    private void receive() {
        for (;;) {
            String text = api.receive(5);
            if (text == null) continue;
            try {
                JSONObject event = new JSONObject(text);
                if (event.optInt("@client_id", id) != id) continue;
                CompletableFuture<JSONObject> result = waiting.remove(event.optInt("@extra"));
                if (result != null) result.complete(event);
                switch (event.optString("@type")) {
                    case "updateAuthorizationState":
                        auth = event.getJSONObject("authorization_state");
                        if ("authorizationStateClosed".equals(auth.optString("@type"))) {
                            groups.clear();
                            id = api.createClientId();
                            api.send(id, obj("getOption","name","version").toString());
                        }
                        java.util.function.Consumer<JSONObject> listener = changed;
                        if (listener != null) listener.accept(auth);
                        break;
                    case "updateNewChat":
                        JSONObject c = event.getJSONObject("chat");
                        String type = c.getJSONObject("type").getString("@type");
                        if (type.equals("chatTypeSupergroup") || type.equals("chatTypeBasicGroup"))
                            groups.put(c.getLong("id"), c.getString("title"));
                        break;
                    case "updateChatTitle":
                        groups.replace(event.getLong("chat_id"), event.getString("title"));
                        break;
                }
            } catch (JSONException ignored) { }
        }
    }

    static class Failure extends Exception {
        final int code;
        Failure(JSONObject event) {
            super(event.optString("message"));
            code = event.optInt("code");
        }
    }

    void send(String type,Object... args) { api.send(id,obj(type,args).toString()); }

    JSONObject call(String type, Object... args) throws Exception {
        int key = seq.incrementAndGet();
        CompletableFuture<JSONObject> future = new CompletableFuture<>();
        waiting.put(key, future);
        try {
            api.send(id, obj(type, args).put("@extra", key).toString());
            JSONObject reply = future.get(type.equals("downloadFile") ? 600 : 60, TimeUnit.SECONDS);
            if ("error".equals(reply.optString("@type"))) throw new Failure(reply);
            return reply;
        } finally { waiting.remove(key); }
    }
}
