package local.mangadl.reader;

import android.graphics.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.zip.*;

// A row is at most two screen widths high. Very long strips are decoded by region.
final class Webtoon extends BaseAdapter {
    private final Main page;
    private final File file;
    private final List<ZipEntry> pages;
    private final ListView view;
    private final int token;
    private final String key, saved;
    private final Chapter chapter;
    private final List<Tile> tiles = new ArrayList<>();
    private static class Tile {
        final int index, width, height, start, end;
        Tile(int index,int w,int h,int y,int bottom) {
            this.index=index; width=w; height=h; start=y; end=bottom;
        }
    }
    Webtoon(Main page,File file,List<ZipEntry> pages,String key,Chapter chapter,Runnable next,boolean more) {
        this.page=page;
        this.file=file;
        this.pages=pages;
        this.key=key;
        this.chapter=chapter;
        saved=key+"/"+chapter.message;
        token=page.generation;
        view=new ListView(page);
        view.setDivider(null);
        view.setDividerHeight(0);
        view.setBackgroundColor(Color.BLACK);
        view.setVerticalScrollBarEnabled(false);
        LinearLayout.LayoutParams fill=new LinearLayout.LayoutParams(-1,0,1);
        fill.setMargins(-page.dp(16),0,-page.dp(16),0);
        page.root.addView(view,fill);
        view.setOnItemClickListener((parent,row,pos,id)->{
            if (pos>=tiles.size()) return;
            int visibility=page.status.getVisibility()==View.VISIBLE?View.GONE:View.VISIBLE;
            for(int i=0;i<page.root.getChildCount();i++) {
                View child=page.root.getChildAt(i);
                if (child!=view) child.setVisibility(visibility);
            }
        });
        Button footer=new Button(page);
        footer.setText(more?"Próximo capítulo  ›":"Voltar aos capítulos");
        footer.setOnClickListener(v->next.run());
        view.addFooterView(footer);
        page.status.setText("Preparando rolagem…");
        page.work.submit(this::measure);
    }
    private void measure() {
        int target=page.prefs.getInt(saved,0);
        int position=0;
        try (ZipFile zip=new ZipFile(file)) {
            for (int i=0;i<pages.size();i++) {
                if (page.generation!=token) return;
                BitmapFactory.Options opt=new BitmapFactory.Options();
                opt.inJustDecodeBounds=true;
                try (InputStream in=zip.getInputStream(zip.getEntry(pages.get(i).getName()))) {
                    BitmapFactory.decodeStream(in,null,opt);
                }
                int w=opt.outWidth,h=opt.outHeight;
                if (w<=0 || h<=0 || w>100000 || h>250000 || h>500L*w) { w=600; h=400; }
                if (i==target) position=tiles.size();
                for (int y=0;y<h;y+=2*w) tiles.add(new Tile(i,w,h,y,Math.min(h,y+2*w)));
            }
        } catch (IOException | RuntimeException ex) {
            page.ui(token,()->page.status.setText("Falha ao ler as imagens. Tente o modo página."));
            return;
        }
        int first=position;
        int shift=page.prefs.getInt(saved+"/strip",0);
        if (first+shift<tiles.size() && shift>=0 && tiles.get(first+shift).index==target) first+=shift;
        int initial=first;
        page.ui(token,()->{
            view.setAdapter(this);
            view.setSelectionFromTop(initial,0);
            view.setOnScrollListener(new AbsListView.OnScrollListener() {
                public void onScrollStateChanged(AbsListView v,int state) {}
                public void onScroll(AbsListView v,int index,int count,int total) {
                    if (page.generation!=token || count==0 || index>=tiles.size()) return;
                    Tile tile=tiles.get(index);
                    int n=tile.index, offset=tile.start/(tile.width*2);
                    page.status.setText("Página "+(n+1)+" de "+pages.size()+"  •  Webtoon");
                    if (page.prefs.getLong(key,0)!=chapter.message || page.prefs.getInt(saved,-1)!=n ||
                        page.prefs.getInt(saved+"/strip",-1)!=offset)
                        page.prefs.edit().putLong(key,chapter.message).putInt(saved,n)
                            .putInt(saved+"/strip",offset).apply();
                }
            });
        });
    }
    public int getCount() { return tiles.size(); }
    public Object getItem(int i) { return tiles.get(i); }
    public long getItemId(int i) { return i; }
    private final class Row extends ImageView {
        volatile Tile bound;
        Row() { super(page); setScaleType(ScaleType.FIT_XY); }
        @Override protected void onMeasure(int width,int height) {
            int w=MeasureSpec.getSize(width);
            setMeasuredDimension(w,Math.max(1,Math.round(w*(float)(bound.end-bound.start)/bound.width)));
        }
    }
    public View getView(int position,View recycled,ViewGroup parent) {
        Row row=recycled instanceof Row?(Row)recycled:new Row();
        Tile t=tiles.get(position);
        if (row.bound==t) return row;
        row.bound=t;
        row.setImageDrawable(null);
        row.requestLayout();
        page.work.submit(()->{
            if (page.generation!=token || row.bound!=t) return;
            try (ZipFile zip=new ZipFile(file);
                 InputStream in=zip.getInputStream(zip.getEntry(pages.get(t.index).getName()))) {
                BitmapFactory.Options opt=new BitmapFactory.Options();
                opt.inSampleSize=1;
                while (t.width/opt.inSampleSize>1440) opt.inSampleSize*=2;
                Bitmap bitmap;
                if (t.start==0 && t.end==t.height) bitmap=BitmapFactory.decodeStream(in,null,opt);
                else {
                    BitmapRegionDecoder decoder=BitmapRegionDecoder.newInstance(in,false);
                    try { bitmap=decoder.decodeRegion(new Rect(0,t.start,t.width,t.end),opt); }
                    finally { decoder.recycle(); }
                }
                if (bitmap==null) throw new IOException();
                page.ui(token,()->{
                    if (row.bound==t) row.setImageBitmap(bitmap);
                    if (position==0) page.covers.firstPage(key,bitmap);
                });
            } catch (IOException | RuntimeException ex) {
                page.ui(token,()->{ if (row.bound==t) row.setImageResource(android.R.drawable.ic_dialog_alert); });
            }
        });
        return row;
    }
}
