package app.spycheck;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Loads a web page as an ordinary app of its own, and returns the status or the error. It is
 * written in Java because the test package contains no Kotlin library outside of a test run.
 */
public final class FetchProvider extends ContentProvider {
    @Override
    public Bundle call(String method, String address, Bundle extras) {
        Bundle out = new Bundle();
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setUseCaches(false);
            c.setRequestProperty("Connection", "close"); // every call is a new connection
            int status = c.getResponseCode();
            try (InputStream in = c.getInputStream()) {
                byte[] b = new byte[8192];
                while (in.read(b) >= 0) { }
            }
            out.putString("result", String.valueOf(status));
        } catch (IOException e) {
            out.putString("result", e.toString());
        }
        return out;
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
