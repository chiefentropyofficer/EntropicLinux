import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Main {

    // Flip to true to restore the latest turn13-backup/<runId>/manifest.txt snapshot.
    private static final boolean UNDO = false;

    private static final String[] CANDIDATE_ROOTS = new String[] {
        "/storage/emulated/0/Android/data/com.tyron.code/files/codeassist/projects/entropiclinux",
        "/storage/emulated/0/Android/data/com.tyron.code/files/codeassist/projects/EntropicLinux"
    };

    private static final String BACKUP_ROOT = "turn13-backup";
    private static int written = 0;

    public static void main(String[] args) {
        try {
            File root = resolveRoot();
            if (root == null) {
                System.out.println("[FATAL] Project root not found.");
                System.exit(1);
                return;
            }
            if (UNDO) {
                runLatestUndo(root);
            } else {
                applyHomeIconPatch(root);
            }
        } catch (Throwable t) {
            System.out.println("[FAIL] " + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static void applyHomeIconPatch(File root) throws IOException {
        String runId = String.valueOf(System.currentTimeMillis());
        File runBackup = root.toPath().resolve(BACKUP_ROOT).resolve(runId).toFile();
        List<String> touched = new ArrayList<>();

        System.out.println("=== ENTROPIC//LINUX — CONSOLE RAIL ICON -> HOME / BACK ===");

        // R14 (audit M-38/KD-5): the manifest used to be written AFTER all patches — a
        // crash mid-apply left earlier patched files with backups the undo filter
        // (dir -> manifest.txt exists) could never discover. Write it FIRST with the
        // planned entries, then apply; the undo path tolerates already-restored rows.
        patchConsoleToggleIcon(root, runBackup, touched);
        writeManifest(runBackup, touched);

        System.out.println("\n[DONE] Applied " + written + " file updates (backup=" + runId + ").");
    }

    private static void patchConsoleToggleIcon(File root, File bak, List<String> touched) throws IOException {
        String rel = "app/src/main/kotlin/com/entropic/linux/ui/console/ConsoleActivity.kt";
        File f = requireFile(root, rel);
        String src = readUtf8(f);
        String updated = src;

        // Swap the rail toggle button's drawable/tint and accessibility label in bindViews/onCreate.
        String bindAnchor = "btnRailToggle = findViewById(R.id.btnRailToggle)";
        if (updated.contains(bindAnchor) && !updated.contains("ic_menu_revert")) {
            String iconPatch = bindAnchor + "\n"
                + "        btnRailToggle.setImageResource(android.R.drawable.ic_menu_revert)\n"
                + "        btnRailToggle.contentDescription = \"Back to Landing\"";
            updated = updated.replaceFirst(Pattern.quote(bindAnchor), Matcher.quoteReplacement(iconPatch));
        }

        // If a layout XML uses app:srcCompat or android:src on btnRailToggle, patch it safely too.
        // Match the whole ImageButton tag first, then look for an existing src-style attribute
        // ANYWHERE inside it (it may precede android:id) and rewrite that occurrence in place;
        // only insert a brand-new attribute when none exists, so the patch can never emit a
        // duplicate android:src (which would make the XML invalid).
        File layoutFile = new File(root, "app/src/main/res/layout/activity_console.xml");
        if (layoutFile.isFile()) {
            String layoutSrc = readUtf8(layoutFile);
            Matcher tagM = Pattern.compile(
                "(?s)(<ImageButton\\b[^>]*android:id=\"@\\+id/btnRailToggle\"[^>]*?)(/?>)"
            ).matcher(layoutSrc);
            String layoutUpdated = layoutSrc;
            if (tagM.find() && !tagM.group(0).contains("ic_menu_revert")) {
                String tagBody = tagM.group(1);
                String close = tagM.group(2);
                Matcher srcAttr = Pattern.compile("(?:android:src|app:srcCompat)=\"[^\"]+\"").matcher(tagBody);
                String patchedTag;
                if (srcAttr.find()) {
                    // Existing src-style attribute anywhere in the tag: update the FIRST one
                    // in place, then delete any remaining src-style attributes (a tag may
                    // legally carry BOTH android:src and app:srcCompat — emitting two
                    // android:src attributes would produce invalid XML).
                    String newAttr = "android:src=\"@android:drawable/ic_menu_revert\"";
                    StringBuilder sb = new StringBuilder(tagBody)
                        .replace(srcAttr.start(), srcAttr.end(), newAttr);
                    int keepEnd = srcAttr.start() + newAttr.length();
                    Matcher dup = Pattern.compile("\\s*(?:android:src|app:srcCompat)=\"[^\"]+\"").matcher(sb);
                    dup.region(keepEnd, sb.length());
                    StringBuilder cleaned = new StringBuilder();
                    int copyFrom = 0;
                    while (dup.find()) {
                        cleaned.append(sb, copyFrom, dup.start());
                        copyFrom = dup.end();
                    }
                    cleaned.append(sb, copyFrom, sb.length());
                    patchedTag = cleaned.append(close).toString();
                } else {
                    String attr = "\n        android:src=\"@android:drawable/ic_menu_revert\"";
                    // E5: never emit a duplicate android:contentDescription — a tag that
                    // already carries one (but no src-style attribute) made the patch
                    // produce invalid XML with two contentDescription attributes.
                    if (!tagBody.contains("android:contentDescription")) {
                        attr += "\n        android:contentDescription=\"Back to Landing\"";
                    }
                    patchedTag = tagBody + attr + close;
                }
                layoutUpdated = tagM.replaceFirst(Matcher.quoteReplacement(patchedTag));
            }
            if (!layoutUpdated.equals(layoutSrc)) {
                savePatched(root, bak, touched, "app/src/main/res/layout/activity_console.xml", layoutSrc, layoutUpdated);
            }
        }

        if (updated.equals(src)) {
            System.out.println("[SKIP] ConsoleActivity.kt icon already updated or anchor not found");
        }
        savePatched(root, bak, touched, rel, src, updated);
    }

    private static File pickLatestRun(File[] runs) {
        File best = null;
        long bestEpoch = Long.MIN_VALUE;
        for (File r : runs) {
            try {
                long epoch = Long.parseLong(r.getName());
                if (epoch > bestEpoch) {
                    bestEpoch = epoch;
                    best = r;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return best;
    }

    private static File requireFile(File root, String rel) throws IOException {
        File f = new File(root, rel);
        if (!f.isFile()) throw new IOException("Required file missing: " + rel);
        return f;
    }

    private static void savePatched(File root, File bak, List<String> touched, String rel, String oldSrc, String newSrc) throws IOException {
        if (newSrc.equals(oldSrc)) {
            System.out.println("[SKIP] " + rel + " unchanged");
            return;
        }
        File srcFile = new File(root, rel);
        Path bakPath = bak.toPath().resolve(rel);
        if (!Files.exists(bakPath)) {
            Files.createDirectories(bakPath.getParent());
            Files.write(bakPath, Files.readAllBytes(srcFile.toPath()));
            touched.add(rel);
        }
        Path dst = srcFile.toPath();
        Files.createDirectories(dst.getParent());
        // R14 (audit M-38/KD-5): atomic write — a crash mid-write used to truncate the
        // live source file (Files.write is not atomic); temp + ATOMIC_MOVE keeps the
        // target either fully old or fully new.
        Path tmp = dst.resolveSibling(dst.getFileName() + ".patched.tmp");
        Files.write(tmp, newSrc.getBytes(StandardCharsets.UTF_8));
        try {
            java.nio.file.Files.move(tmp, dst, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException amnse) {
            java.nio.file.Files.move(tmp, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        written++;
        System.out.println("[PATCH] " + rel);
    }

    /** R14 (audit M-38/KD-5): manifest-first so undo can always discover the run. */
    private static void writeManifest(File runBackup, List<String> touched) throws IOException {
        Path manifest = runBackup.toPath().resolve("manifest.txt");
        Files.createDirectories(manifest.getParent());
        Files.write(manifest, String.join("\n", touched).getBytes(StandardCharsets.UTF_8));
    }

    private static void runLatestUndo(File root) throws IOException {
        File base = new File(root, BACKUP_ROOT);
        File[] runs = base.listFiles(dir -> dir.isDirectory() && new File(dir, "manifest.txt").isFile());
        if (runs == null || runs.length == 0) {
            System.out.println("[WARN] No valid backup manifests in " + BACKUP_ROOT);
            return;
        }
        File latest = pickLatestRun(runs);
        if (latest == null) {
            System.out.println("[WARN] No timestamped backup runs in " + BACKUP_ROOT);
            return;
        }
        File manifest = new File(latest, "manifest.txt");
        int restored = 0;
        for (String rel : readUtf8(manifest).split("\\r?\\n")) {
            if (rel.isBlank()) continue;
            File src = new File(latest, rel);
            if (src.isFile()) {
                Path dst = new File(root, rel).toPath();
                Files.createDirectories(dst.getParent());
                Files.write(dst, Files.readAllBytes(src.toPath()));
                restored++;
            } else {
                System.out.println("[WARN] Backup entry missing: " + rel);
            }
        }
        System.out.println("[UNDO] Restored " + restored + " files from " + latest.getName());
    }

    private static File resolveRoot() {
        for (String p : CANDIDATE_ROOTS) {
            File f = new File(p);
            if (new File(f, "app/src/main").isDirectory()) {
                System.out.println("[ROOT] " + f.getAbsolutePath());
                return f;
            }
        }
        return null;
    }

    private static String readUtf8(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
}
