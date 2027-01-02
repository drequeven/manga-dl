package local.mangadl.reader;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;

public final class UpdateProvider extends ContentProvider {
    public boolean onCreate() { return true; }
    private File apk(Uri uri) {
        if (!"/update.apk".equals(uri.getPath())) throw new IllegalArgumentException();
        return new File(getContext().getCacheDir(),"update.apk");
    }
    public String getType(Uri uri) { return "application/vnd.android.package-archive"; }
    public ParcelFileDescriptor openFile(Uri uri,String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(apk(uri),ParcelFileDescriptor.MODE_READ_ONLY);
    }
    public Cursor query(Uri uri,String[] cols,String selection,String[] args,String order) {
        File file=apk(uri);
        MatrixCursor c=new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE});
        c.addRow(new Object[]{"MangaDL.apk",file.length()});
        return c;
    }
    public Uri insert(Uri uri,ContentValues values) { throw new UnsupportedOperationException(); }
    public int update(Uri uri,ContentValues values,String s,String[] args) { throw new UnsupportedOperationException(); }
    public int delete(Uri uri,String s,String[] args) { throw new UnsupportedOperationException(); }
}
