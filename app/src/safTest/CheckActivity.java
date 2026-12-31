package dev.bld.safcheck.ipc;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static android.provider.DocumentsContract.*;

/** Standalone SAF caller. Never shares the provider process, UID or signing requirements. */
public final class CheckActivity extends Activity {
    private static final String TAG = "BldSafIpc";
    private static final String AUTHORITY = "com.bitlockerdroid.provider";
    private ContentResolver resolver;
    private int falseSuccesses;
    private int rejected;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        resolver = getContentResolver();
        String root = getIntent().getStringExtra("root");
        if (root == null || !root.matches("[A-Za-z0-9_=-]+:-?[0-9]+")) {
            finish();
            return;
        }
        if (state == null) {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(EXTRA_INITIAL_URI, buildRootUri(AUTHORITY, root)), 1);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK) {
            Log.i(TAG, "Cancelled");
            finish();
            return;
        }
        Uri tree = data.getData();
        new Thread(() -> {
            try {
                String id = getTreeDocumentId(tree);
                String root = getIntent().getStringExtra("root");
                require(AUTHORITY.equals(tree.getAuthority()) && id.startsWith(root + ":"), "Wrong volume");
                String name = "BldSaf-" + UUID.randomUUID();
                Log.i(TAG, "Start " + name);
                Uri work = create(buildDocumentUriUsingTree(tree, id), name, true);
                for (String mode : new String[]{"rw", "rwt", "w"}) exercise(work, mode);
                verify(work);
                require(deleteDocument(resolver, work), "Cleanup failed");
                Log.i(TAG, "Cleaned. Rejected=" + rejected + " falseSuccesses=" + falseSuccesses);
                require(falseSuccesses == 0 && rejected == 15, "Incorrect caller results");
                Log.i(TAG, "PASS");
            } catch (Exception e) {
                Log.e(TAG, "FAIL", e);
            } finally {
                finish();
            }
        }).start();
    }

    private static void require(boolean condition, String message) throws IOException {
        if (!condition) throw new IOException(message);
    }

    private Uri create(Uri parent, String name, boolean directory) throws Exception {
        return Objects.requireNonNull(createDocument(resolver, parent,
            directory ? Document.MIME_TYPE_DIR : "application/octet-stream", name));
    }

    private void verify(Uri dir, String... expected) throws Exception {
        Set<String> actual = new HashSet<>();
        Uri children = buildChildDocumentsUriUsingTree(dir, getDocumentId(dir));
        try (Cursor c = resolver.query(children, new String[]{Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            while (c.moveToNext()) actual.add(c.getString(0));
        }
        require(actual.equals(new HashSet<>(Arrays.asList(expected))), "Unexpected directory entries");
    }

    private interface Operation { boolean run() throws Exception; }

    private void expectBusy(String operation, Operation op) throws Exception {
        boolean success;
        try {
            success = op.run();
        } catch (IllegalStateException busy) {
            Log.i(TAG, operation + " rejected: " + busy.getMessage());
            rejected++;
            return;
        }
        // Record every bad reply before failing, so an unchanged test tree can still be cleaned.
        Log.i(TAG, operation + " returned success=" + success);
        if (success) falseSuccesses++;
        else rejected++;
    }

    private void exercise(Uri work, String mode) throws Exception {
        Log.i(TAG, "Mode " + mode);
        Uri src = create(work, "src", true);
        Uri dst = create(work, "dst", true);
        Uri file = create(src, "file.bin", false);
        byte[] part = new byte[8192];
        new Random(164).nextBytes(part);
        ParcelFileDescriptor fd = Objects.requireNonNull(resolver.openFileDescriptor(file, mode));
        try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {
            out.write(part);
            expectBusy("rename parent", () -> renameDocument(resolver, src, "changed") != null);
            expectBusy("move parent", () -> moveDocument(resolver, src, work, dst) != null);
            expectBusy("move file", () -> moveDocument(resolver, file, src, dst) != null);
            expectBusy("rename file", () -> renameDocument(resolver, file, "changed.bin") != null);
            expectBusy("delete file", () -> deleteDocument(resolver, file));
            verify(work, "src", "dst");
            verify(src, "file.bin");
            verify(dst);
            out.write(part);
        }
        // Proxy release and pipe drain run asynchronously in the provider.
        Thread.sleep(700);
        Uri renamed = Objects.requireNonNull(renameDocument(resolver, src, "renamed"));
        verify(work, "renamed", "dst");
        Uri moved = Objects.requireNonNull(moveDocument(resolver, file, renamed, dst));
        verify(renamed);
        verify(dst, "file.bin");
        try (InputStream in = new BufferedInputStream(resolver.openInputStream(moved))) {
            for (int i = 0; i < 2; i++) {
                for (byte value : part) require(in.read() == (value & 255), "Content mismatch");
            }
            require(in.read() == -1, "Wrong size");
        }
        require(deleteDocument(resolver, moved) && deleteDocument(resolver, renamed)
            && deleteDocument(resolver, dst), "Cleanup failed");
        verify(work);
        Log.i(TAG, mode + " verified 16384 bytes and cleanup");
    }
}
