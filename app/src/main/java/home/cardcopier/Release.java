package home.cardcopier;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What GitHub lists as the newest version (the release's latest.json, written by the release workflow), and the rules
 * a download has to pass before it's installed. All of it comes off the internet, so it's checked before it's used.
 */
final class Release {
    private static final String APP = "home.cardcopier";
    private static final Pattern VERSION = Pattern.compile("[0-9]{1,4}(\\.[0-9]{1,4}){0,3}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    /** Far more than Card Copier will ever need: a mistake can't fill the phone. */
    static final long MAX_SIZE = 40L * 1024 * 1024;
    private static final int MAX_NOTES = 6;
    private static final int MAX_NOTE = 300;

    final long versionCode;
    final String versionName;
    final long size;
    /** SHA-256 of the app file, in lower-case hex. */
    final String sha256;
    /** What's new, one line each. */
    final List<String> notes;

    /** GitHub answered, but not with something that can be used. Not the same as having no connection. */
    static final class Unusable extends IOException {
        Unusable(String message) {
            super(message);
        }
    }

    private Release(long versionCode, String versionName, long size, String sha256, List<String> notes) {
        this.versionCode = versionCode;
        this.versionName = versionName;
        this.size = size;
        this.sha256 = sha256;
        this.notes = notes;
    }

    /** Reads latest.json. Anything missing, odd or meant for another app is an error, never a guess. */
    static Release parse(String json) throws Unusable {
        try {
            JSONObject o = new JSONObject(json);
            long code = o.getLong("versionCode");
            String name = o.getString("versionName");
            long size = o.getLong("size");
            String sha = o.getString("sha256");
            if (!APP.equals(o.getString("app")) || code <= 0 || !VERSION.matcher(name).matches()
                    || size <= 0 || size > MAX_SIZE || !SHA256.matcher(sha).matches()) {
                throw new Unusable("latest.json isn't valid");
            }
            List<String> notes = new ArrayList<>();
            JSONArray lines = o.optJSONArray("notes");
            for (int i = 0; lines != null && i < lines.length() && notes.size() < MAX_NOTES; i++) {
                String line = lines.optString(i).trim();
                if (!line.isEmpty()) {
                    notes.add(line.length() > MAX_NOTE ? line.substring(0, MAX_NOTE - 1).trim() + "…" : line);
                }
            }
            return new Release(code, name, size, sha, Collections.unmodifiableList(notes));
        } catch (JSONException e) {
            throw new Unusable("latest.json isn't valid: " + e.getMessage());
        }
    }

    /** The same facts as latest.json, to remember a download that's waiting to be installed. */
    String toJson() {
        try {
            return new JSONObject().put("app", APP).put("versionCode", versionCode).put("versionName", versionName)
                    .put("size", size).put("sha256", sha256).put("notes", new JSONArray(notes)).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e); // only for null names and infinite numbers
        }
    }

    /** The app file's name: always made from the version, never taken from the internet. */
    String fileName() {
        return "CardCopier-" + versionName + ".apk";
    }

    /** What matters about an app file, or about the app that's on the phone. */
    static final class Apk {
        final String packageName;
        final long versionCode;
        /** SHA-256 of each signing certificate. */
        final Set<String> signers;

        Apk(String packageName, long versionCode, Set<String> signers) {
            this.packageName = packageName;
            this.versionCode = versionCode;
            this.signers = signers;
        }
    }

    /** Why a download isn't installed. */
    enum Refusal {
        /** Not an app, or changed after it was signed. */
        UNREADABLE,
        /** A different app. */
        OTHER_APP,
        /** Not signed with the key this Card Copier is signed with. */
        WRONG_KEY,
        /** Not the version that was listed, or not newer than this one. */
        WRONG_VERSION
    }

    /**
     * The checks on a finished download; null means it may be installed. Android checks the key and the version again
     * by itself, so a mistake here still couldn't put someone else's app over this one.
     *
     * @param file what the download says it is, or null when Android couldn't read it as a properly signed app
     */
    Refusal refuse(Apk file, Apk installed) {
        if (file == null) {
            return Refusal.UNREADABLE;
        }
        if (!installed.packageName.equals(file.packageName)) {
            return Refusal.OTHER_APP;
        }
        if (file.signers.isEmpty() || !file.signers.equals(installed.signers)) {
            return Refusal.WRONG_KEY;
        }
        if (file.versionCode != versionCode || file.versionCode <= installed.versionCode) {
            return Refusal.WRONG_VERSION;
        }
        return null;
    }
}
