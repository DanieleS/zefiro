package com.limelight.preferences;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;
import androidx.test.core.app.ApplicationProvider;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@Config(sdk = {33})
@RunWith(RobolectricTestRunner.class)
public class SettingsBackupTest {

    private static JSONObject typed(String type, Object value) throws JSONException {
        return new JSONObject().put("t", type).put("v", value);
    }

    private static String base64(String text) {
        return android.util.Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
    }

    private static JSONObject reparse(JSONObject backup) throws Exception {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        SettingsBackup.write(backup, file);
        return SettingsBackup.read(new ByteArrayInputStream(file.toByteArray()));
    }

    private static JSONObject backupOf(JSONObject prefs) throws Exception {
        return SettingsBackup.read(new ByteArrayInputStream(new JSONObject()
                .put("format", SettingsBackup.FORMAT).put("version", SettingsBackup.VERSION)
                .put("prefs", prefs)
                .toString().getBytes(StandardCharsets.UTF_8)));
    }

    private static void writeFile(File file, byte[] content) throws Exception {
        file.getParentFile().mkdirs();
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(content);
        }
    }

    @Test
    public void exportThenImportRestoresEverything() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        SharedPreferences defaults = PreferenceManager.getDefaultSharedPreferences(context);
        defaults.edit().clear()
                .putBoolean("checkbox_show_onscreen_controls", true)
                .putInt("seekbar_osc_opacity", 42)
                .putString("list_fps", "90")
                .commit();
        context.getSharedPreferences("OSC", Context.MODE_PRIVATE).edit().putString("btn", "{\"x\":1}").commit();
        context.getSharedPreferences("specialPrefs", Context.MODE_PRIVATE).edit().putString("special_key", "[]").commit();
        context.getSharedPreferences("HiddenApps", Context.MODE_PRIVATE).edit()
                .putStringSet("hidden", new HashSet<>(Arrays.asList("a", "b"))).commit();
        File profiles = new File(context.getFilesDir(), "profiles/profiles.json");
        writeFile(profiles, "{\"profiles\":[]}".getBytes(StandardCharsets.UTF_8));
        context.getSharedPreferences("GlPreferences", Context.MODE_PRIVATE).edit().putString("gl", "cache").commit();

        JSONObject backup = reparse(SettingsBackup.export(context));
        assertFalse(backup.getJSONObject("prefs").has("GlPreferences"));

        // Wipe everything, add junk that the import must replace
        defaults.edit().clear().putString("list_fps", "30").commit();
        context.getSharedPreferences("OSC", Context.MODE_PRIVATE).edit().clear().putString("other", "x").commit();
        context.getSharedPreferences("specialPrefs", Context.MODE_PRIVATE).edit().clear().commit();
        context.getSharedPreferences("HiddenApps", Context.MODE_PRIVATE).edit().clear().commit();
        profiles.delete();
        context.getSharedPreferences("GlPreferences", Context.MODE_PRIVATE).edit().putString("gl", "other device").commit();

        SettingsBackup.ImportPlan plan = SettingsBackup.analyze(context, backup);
        assertFalse(String.join("\n", plan.unsupported), plan.hasUnsupported());
        SettingsBackup.restore(context, backup, plan);

        assertTrue(defaults.getBoolean("checkbox_show_onscreen_controls", false));
        assertEquals(42, defaults.getInt("seekbar_osc_opacity", 0));
        assertEquals("90", defaults.getString("list_fps", null));
        assertEquals("{\"x\":1}", context.getSharedPreferences("OSC", Context.MODE_PRIVATE).getString("btn", null));
        assertNull(context.getSharedPreferences("OSC", Context.MODE_PRIVATE).getString("other", null));
        assertEquals("[]", context.getSharedPreferences("specialPrefs", Context.MODE_PRIVATE).getString("special_key", null));
        assertEquals(new HashSet<>(Arrays.asList("a", "b")),
                context.getSharedPreferences("HiddenApps", Context.MODE_PRIVATE).getStringSet("hidden", null));
        assertEquals("{\"profiles\":[]}", new String(Files.readAllBytes(profiles.toPath()), StandardCharsets.UTF_8));
        assertEquals("other device", context.getSharedPreferences("GlPreferences", Context.MODE_PRIVATE).getString("gl", null));
    }

    @Test
    public void importKeepsTheStateTheAppKeepsForItself() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        SharedPreferences defaults = PreferenceManager.getDefaultSharedPreferences(context);
        defaults.edit().clear()
                .putString("list_fps", "60")
                .putFloat("number_zoom_scale", 2f)
                .putString("cocoon_sync_folder", "content://local/folder")
                .commit();

        JSONObject backup = backupOf(new JSONObject().put("default", new JSONObject()
                .put("list_fps", typed("s", "120"))
                .put("cocoon_sync_folder", typed("s", "content://other/folder"))));
        SettingsBackup.ImportPlan plan = SettingsBackup.analyze(context, backup);
        assertTrue(plan.unsupported.toString(), plan.unsupported.isEmpty());
        SettingsBackup.restore(context, backup, plan);

        assertEquals("120", defaults.getString("list_fps", null));
        assertEquals(2f, defaults.getFloat("number_zoom_scale", 0f), 0f);
        assertEquals("content://local/folder", defaults.getString("cocoon_sync_folder", null));
    }

    @Test
    public void deviceSpecificSettingsAreNotExported() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear()
                .putString("list_fps", "60")
                .putString("cocoon_sync_folder", "content://local/folder")
                .putFloat("number_zoom_scale", 2f)
                .commit();

        JSONObject defaults = SettingsBackup.export(context).getJSONObject("prefs").getJSONObject("default");
        assertTrue(defaults.has("list_fps"));
        assertFalse(defaults.has("cocoon_sync_folder"));
        assertFalse(defaults.has("number_zoom_scale"));
    }

    @Test
    public void pairedComputersAreNeverExportedAndKeptOnImport() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File dataDir = context.getFilesDir().getParentFile();
        writeFile(new File(dataDir, "files/client.key"), "exported".getBytes(StandardCharsets.UTF_8));
        writeFile(new File(dataDir, "files/client.crt"), "crt-exported".getBytes(StandardCharsets.UTF_8));
        writeFile(new File(dataDir, "databases/computers4.db"), "db-exported".getBytes(StandardCharsets.UTF_8));

        JSONObject backup = SettingsBackup.export(context);
        assertFalse(backup.has("pairing"));
        String text = backup.toString();
        assertFalse(text.contains(base64("exported")));
        assertFalse(text.contains(base64("crt-exported")));
        assertFalse(text.contains(base64("db-exported")));
        assertFalse(text.contains("client.key"));
        assertFalse(text.contains("computers4"));

        writeFile(new File(dataDir, "files/client.key"), "local".getBytes(StandardCharsets.UTF_8));
        SettingsBackup.restore(context, backup, SettingsBackup.analyze(context, backup));
        assertEquals("local", new String(Files.readAllBytes(new File(dataDir, "files/client.key").toPath()),
                StandardCharsets.UTF_8));
    }

    @Test(expected = JSONException.class)
    public void aFileThatIsNotABackupIsRejected() throws Exception {
        SettingsBackup.read(new ByteArrayInputStream("{\"hello\":1}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void newerFileOnlyImportsWhatThisVersionKnows() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        SharedPreferences defaults = PreferenceManager.getDefaultSharedPreferences(context);
        defaults.edit().clear().commit();

        JSONObject backup = SettingsBackup.read(new ByteArrayInputStream(new JSONObject()
                .put("format", SettingsBackup.FORMAT).put("version", SettingsBackup.VERSION + 1)
                .put("appVersion", "9.9.9")
                .put("future", new JSONObject())
                .put("pairing", new JSONObject().put("encrypted", false))
                .put("prefs", new JSONObject()
                        .put("default", new JSONObject()
                                .put("list_fps", typed("s", "120"))
                                .put("future_setting", typed("b", true))
                                // The screen stores an Int for the opacity, not a String
                                .put("seekbar_osc_opacity", typed("s", "oops"))
                                .put("checkbox_show_onscreen_controls", typed("b", true)))
                        .put("FutureGroup", new JSONObject().put("x", typed("s", "y"))))
                .toString().getBytes(StandardCharsets.UTF_8)));

        SettingsBackup.ImportPlan plan = SettingsBackup.analyze(context, backup);
        assertTrue(plan.isFromNewerVersion());
        String report = String.join("\n", plan.unsupported);
        assertTrue(report, report.contains("future_setting"));
        assertTrue(report, report.contains("seekbar_osc_opacity"));
        assertTrue(report, report.contains("FutureGroup"));
        assertTrue(report, report.contains("future\""));
        assertTrue(report, report.contains("Paired computers"));
        assertFalse(report, report.contains("list_fps"));

        SettingsBackup.restore(context, backup, plan);
        assertEquals("120", defaults.getString("list_fps", null));
        assertTrue(defaults.getBoolean("checkbox_show_onscreen_controls", false));
        assertFalse(defaults.contains("future_setting"));
        assertFalse(defaults.contains("seekbar_osc_opacity"));
        assertNull(context.getSharedPreferences("FutureGroup", Context.MODE_PRIVATE).getString("x", null));
    }

    @Test
    public void failedImportRestoresThePreviousSettings() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        SharedPreferences defaults = PreferenceManager.getDefaultSharedPreferences(context);
        defaults.edit().clear().putString("list_fps", "60").commit();

        JSONObject backup = SettingsBackup.read(new ByteArrayInputStream(new JSONObject()
                .put("format", SettingsBackup.FORMAT).put("version", SettingsBackup.VERSION)
                .put("prefs", new JSONObject().put("default", new JSONObject().put("list_fps", typed("s", "120"))))
                .put("data", new JSONObject().put("files/profiles/profiles.json", base64("{}")))
                .toString().getBytes(StandardCharsets.UTF_8)));
        // A file in the way of the profiles directory makes the import fail after the settings were written
        File blocker = new File(context.getFilesDir(), "profiles");
        deleteRecursively(blocker);
        writeFile(blocker, new byte[]{1});
        try {
            SettingsBackup.restore(context, backup, SettingsBackup.analyze(context, backup));
            org.junit.Assert.fail("The import should have failed");
        } catch (java.io.IOException expected) {
        } finally {
            blocker.delete();
        }
        assertEquals("60", defaults.getString("list_fps", null));
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    /** Files that aren't settings (library markers, caches...) are neither exported nor touched. */
    @Test
    public void otherFilesOfTheAppAreLeftAlone() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        context.getSharedPreferences("_has_set_default_values", Context.MODE_PRIVATE).edit().putBoolean("_has_set_default_values", true).commit();
        context.getSharedPreferences("SomeLibrary", Context.MODE_PRIVATE).edit().putString("state", "local").commit();
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString("list_fps", "90").commit();

        JSONObject backup = reparse(SettingsBackup.export(context));
        assertFalse(backup.getJSONObject("prefs").has("_has_set_default_values"));
        assertFalse(backup.getJSONObject("prefs").has("SomeLibrary"));
        SettingsBackup.ImportPlan plan = SettingsBackup.analyze(context, backup);
        assertTrue(plan.unsupported.toString(), plan.unsupported.isEmpty());

        context.getSharedPreferences("SomeLibrary", Context.MODE_PRIVATE).edit().putString("state", "changed").commit();
        SettingsBackup.restore(context, backup, plan);
        assertEquals("changed", context.getSharedPreferences("SomeLibrary", Context.MODE_PRIVATE).getString("state", null));
        assertTrue(context.getSharedPreferences("_has_set_default_values", Context.MODE_PRIVATE).getBoolean("_has_set_default_values", false));
        assertEquals("90", PreferenceManager.getDefaultSharedPreferences(context).getString("list_fps", null));
    }

    /** Every setting of the settings screen survives an export / import. */
    @Test
    public void everySettingOfTheSettingsScreenIsImported() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        SharedPreferences defaults = PreferenceManager.getDefaultSharedPreferences(context);
        Map<String, String> screen = SettingsBackup.supportedSettings(context);
        assertTrue("Settings screen not read", screen.size() > 100);

        SharedPreferences.Editor editor = defaults.edit().clear();
        int typed = 0;
        for (Map.Entry<String, String> setting : screen.entrySet()) {
            String type = setting.getValue();
            if (type == null) {
                continue;
            }
            typed++;
            switch (type) {
                case "b": editor.putBoolean(setting.getKey(), true); break;
                case "i": editor.putInt(setting.getKey(), 7); break;
                case "ss": editor.putStringSet(setting.getKey(), new HashSet<>(Collections.singletonList("x"))); break;
                default: editor.putString(setting.getKey(), "imported"); break;
            }
        }
        // State saved by the app itself, not a setting of the screen
        editor.putFloat("number_zoom_scale", 2f);
        editor.commit();
        assertTrue(typed > 100);

        JSONObject backup = reparse(SettingsBackup.export(context));
        assertFalse(backup.getJSONObject("prefs").getJSONObject("default").has("number_zoom_scale"));
        defaults.edit().clear().commit();
        SettingsBackup.ImportPlan plan = SettingsBackup.analyze(context, backup);
        assertTrue(plan.unsupported.toString(), plan.unsupported.isEmpty());
        SettingsBackup.restore(context, backup, plan);

        for (Map.Entry<String, String> setting : screen.entrySet()) {
            if (setting.getValue() != null) {
                assertTrue("Not imported: " + setting.getKey(), defaults.contains(setting.getKey()));
            }
        }
        assertFalse(defaults.contains("number_zoom_scale"));
    }
}
