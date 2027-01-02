package local.mangadl.reader;

import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.function.IntConsumer;

final class Gallery extends BaseAdapter {
    private final Main page;
    private final long chat;
    private final GridView grid;
    private final EditText search;
    private final Map<Integer,String> titles = new HashMap<>();
    private final List<Integer> visible = new ArrayList<>();

    Gallery(Main owner,long chat,IntConsumer open) {
        this.page = owner;
        this.chat = chat;
        search = page.field("Buscar obra…",InputType.TYPE_CLASS_TEXT);
        search.setBackground(box(0xff222634,14));
        search.setPadding(dp(16),dp(12),dp(16),dp(12));
        grid = new GridView(page);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(dp(136));
        grid.setHorizontalSpacing(dp(12));
        grid.setVerticalSpacing(dp(16));
        grid.setPadding(0,dp(16),0,dp(12));
        grid.setClipToPadding(false);
        grid.setAdapter(this);
        grid.setOnItemClickListener((p,v,i,id) -> open.accept(visible.get(i)));
        page.root.addView(grid,new LinearLayout.LayoutParams(-1,0,1));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int i,int n,int a) {}
            public void onTextChanged(CharSequence s,int i,int b,int n) {}
            public void afterTextChanged(Editable s) { filter(); }
        });
    }

    void update(Map<Integer,String> data) {
        titles.putAll(data);
        filter();
    }

    String title(int id) { return titles.get(id); }
    private void filter() {
        String term = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        visible.clear();
        for (int id: titles.keySet()) if (title(id).toLowerCase(Locale.ROOT).contains(term)) visible.add(id);
        visible.sort(Comparator.comparing(this::title,String.CASE_INSENSITIVE_ORDER));
        page.status.setText((term.isEmpty() ? "" : visible.size()+" de ")+titles.size()+" tópicos");
        notifyDataSetChanged();
    }
    public int getCount() { return visible.size(); }
    public String getItem(int position) { return title(visible.get(position)); }
    public long getItemId(int position) { return visible.get(position); }
    public boolean hasStableIds() { return true; }
    private int dp(int n) { return page.dp(n); }
    private GradientDrawable box(int color,int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }
    private TextView text(int size,int color) {
        TextView t = new TextView(page);
        t.setTextColor(color);
        t.setTextSize(size);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }
    private class Card extends LinearLayout {
        final TextView initials = text(34,0xffeeeaff), name = text(15,0xffeef1f7), tag = text(11,0xffffffff);
        final ImageView image = new ImageView(page);
        final FrameLayout art = new FrameLayout(page);
        Card() {
            super(page);
            setOrientation(VERTICAL);
            setBackground(box(0xff181b24,14));
            setClipToOutline(true);
            initials.setGravity(Gravity.CENTER);
            art.addView(initials,-1,-1);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            art.addView(image,-1,-1);
            tag.setBackground(box(0xe00f1117,8));
            tag.setPadding(dp(8),dp(4),dp(8),dp(4));
            FrameLayout.LayoutParams badge = new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.START);
            badge.setMargins(dp(9),dp(9),0,0);
            art.addView(tag,badge);
            addView(art,-1,dp(190));
            name.setPadding(dp(11),dp(9),dp(11),dp(10));
            name.setLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            addView(name,-1,-2);
        }
        @Override protected void onMeasure(int width,int height) {
            art.getLayoutParams().height = MeasureSpec.getSize(width)*4/3;
            super.onMeasure(width,height);
        }
    }
    public View getView(int pos,View recycled,ViewGroup parent) {
        Card card = recycled instanceof Card ? (Card)recycled : new Card();
        int id = visible.get(pos);
        String key = chat+"/"+id;
        String title = title(id).trim();
        card.name.setText(title);
        StringBuilder initials = new StringBuilder();
        for (String part:title.split("\\s+")) {
            if (!part.isEmpty()) initials.appendCodePoint(part.codePointAt(0));
            if (initials.length()>=2) break;
        }
        card.initials.setText(initials.toString().toUpperCase(Locale.ROOT));
        int hue = Math.floorMod(title.hashCode(),125)+180;
        card.art.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
            new int[]{Color.HSVToColor(new float[]{hue,.55f,.57f}),0xff191a30}));
        long msg = page.prefs.getLong(key,0);
        card.tag.setText(msg==0 ? "TÓPICO "+id : "▶  Pág. "+(page.prefs.getInt(key+"/"+msg,0)+1));
        page.covers.bind(card.image,key);
        return card;
    }
}
