package com.christian.gravadorsapo;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

// Serve apenas o APK de atualizacao baixado em cache/updates
// para o instalador do Android e o .txt de diagnostico em
// cache/diagnosticos pra folha de compartilhamento.
// Mesmo desenho provado no NV-CAT: sem caminho arbitrario.
public class UpdateFileProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains(".."))
            throw new FileNotFoundException("arquivo invalido");
        String lower = name.toLowerCase();
        File f;
        if (lower.endsWith(".apk"))
            f = new File(new File(getContext().getCacheDir(), "updates"), name);
        else if (lower.endsWith(".txt") && lower.startsWith("frogg-diagnostico-"))
            f = new File(new File(getContext().getCacheDir(), "diagnosticos"), name);
        else
            throw new FileNotFoundException("arquivo invalido");
        if (!f.exists()) throw new FileNotFoundException(name);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name != null && name.toLowerCase().endsWith(".txt"))
            return "text/plain";
        return "application/vnd.android.package-archive";
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
