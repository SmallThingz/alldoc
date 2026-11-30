package app.smallthingz.alldoc.sharefixture;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.ResultReceiver;
import android.provider.OpenableColumns;
import java.security.MessageDigest;

/** Runs as the test APK's UID, not the instrumented application's UID. Android APIs only. */
public final class OriginalShareReceiverActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        final Intent request = getIntent();
        final ResultReceiver receiver = request.getParcelableExtra("report");
        setContentView(new android.view.View(this));
        getWindow().getDecorView().post(() -> receive(request, receiver,
            getWindow().getDecorView().getDisplay().getDisplayId()));
    }
    private void receive(Intent request, ResultReceiver receiver, int display) {
        new Thread(() -> {
            Bundle result = new Bundle();
            result.putInt("uid", Process.myUid());
            result.putInt("display", display);
            try {
                Uri uri = request.getParcelableExtra(Intent.EXTRA_STREAM);
                if (!Intent.ACTION_SEND.equals(request.getAction()) || uri == null || request.getClipData() == null ||
                    !uri.equals(request.getClipData().getItemAt(0).getUri())) throw new AssertionError("Missing stream/ClipData");
                result.putString("intentMime", request.getType());
                result.putString("mime", getContentResolver().getType(uri));
                try (Cursor rows = getContentResolver().query(uri, null, null, null, null)) {
                    if (rows == null || !rows.moveToFirst()) throw new AssertionError("Missing metadata");
                    result.putString("name", rows.getString(rows.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)));
                    result.putLong("size", rows.getLong(rows.getColumnIndexOrThrow(OpenableColumns.SIZE)));
                }
                result.putString("hash", readHash(uri));
                result.putString("reopenedHash", readHash(uri));
                boolean writeDenied = false;
                try (ParcelFileDescriptor ignored = getContentResolver().openFileDescriptor(uri, "w")) { }
                catch (SecurityException | java.io.FileNotFoundException expected) { writeDenied = true; }
                result.putBoolean("writeDenied", writeDenied);
                Uri ungranted = request.getParcelableExtra("ungranted");
                boolean otherDenied = false;
                try (ParcelFileDescriptor ignored = getContentResolver().openFileDescriptor(ungranted, "r")) { }
                catch (SecurityException expected) { otherDenied = true; }
                result.putBoolean("otherDenied", otherDenied);
            } catch (Throwable failure) { result.putString("failure", failure.toString()); }
            finally {
                if (receiver != null) receiver.send(0, result);
                runOnUiThread(this::finishAndRemoveTask);
            }
        }, "share-fixture-read").start();
    }
    private String readHash(Uri uri) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (ParcelFileDescriptor descriptor = getContentResolver().openFileDescriptor(uri, "r")) {
            if (descriptor == null) throw new AssertionError("Missing descriptor");
            try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
            }
        }
        StringBuilder result = new StringBuilder();
        for (byte value : digest.digest()) result.append(String.format("%02x", value & 255));
        return result.toString();
    }
}
