package org.hirn3.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.MediaStore;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient.FileChooserParams;
import android.widget.Toast;

/** "Choose pictures", "Take a photo" and "Add a PDF" of the page. */
final class FilePicker {
    private final Activity activity;
    private final int files, camera;
    private ValueCallback<Uri[]> done;
    private Uri photo;

    FilePicker(Activity a, int files, int camera) { activity = a; this.files = files; this.camera = camera; }

    boolean show(ValueCallback<Uri[]> callback, FileChooserParams p) {
        cancel();
        done = callback;
        if (p.isCaptureEnabled()) {
            if (activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) takePhoto();
            else activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, camera);
            return true;
        }
        boolean pictures = p.getAcceptTypes().length > 0;
        for (String one : p.getAcceptTypes()) for (String t : one.split(",")) if (!t.trim().startsWith("image/")) pictures = false;
        Intent i = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(pictures ? "image/*" : "*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
        start(i, files);
        return true;
    }

    private void start(Intent i, int code) {
        try { activity.startActivityForResult(i, code); }
        catch (RuntimeException e) { finish(null); Toast.makeText(activity, "No app on this phone can do this.", Toast.LENGTH_LONG).show(); }
    }

    private void takePhoto() {
        ContentValues v = new ContentValues();           // the photo is also kept in the gallery, album "Hirn3"
        v.put(MediaStore.Images.Media.DISPLAY_NAME, "Hirn3_" + System.currentTimeMillis() + ".jpg");
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Hirn3");
        try { photo = activity.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v); } catch (RuntimeException e) { photo = null; }
        if (photo == null) { finish(null); return; }
        Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, photo)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(ClipData.newRawUri("", photo));
        start(i, camera);
    }

    void permission(int code, int[] given) {
        if (code != camera || done == null) return;
        if (given.length > 0 && given[0] == PackageManager.PERMISSION_GRANTED) takePhoto(); else finish(null);
    }

    boolean result(int code, int result, Intent data) {
        if (code != files && code != camera) return false;
        Uri[] got = null;
        if (result == Activity.RESULT_OK) {
            if (code == camera) got = photo == null ? null : new Uri[]{photo};
            else if (data != null && data.getClipData() != null) {
                got = new Uri[data.getClipData().getItemCount()];
                for (int i = 0; i < got.length; i++) got[i] = data.getClipData().getItemAt(i).getUri();
            } else if (data != null && data.getData() != null) got = new Uri[]{data.getData()};
        }
        finish(got);
        return true;
    }

    void cancel() { finish(null); }

    private void finish(Uri[] got) {
        if (photo != null && got == null) try { activity.getContentResolver().delete(photo, null, null); } catch (RuntimeException ignored) { }
        photo = null;
        ValueCallback<Uri[]> d = done;
        done = null;
        if (d != null) d.onReceiveValue(got);
    }
}
