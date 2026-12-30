package play.data.parsing;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;

import org.apache.commons.io.FileUtils;

import play.Play;
import play.PlayPlugin;
import play.exceptions.UnexpectedException;
import play.utils.PlayThreadLocal;

/**
 *  Creates temporary folders for file parsing, and deletes
 *  it after request completion.
 */
public class TempFilePlugin extends PlayPlugin {

    public static final ThreadLocal<File> tempFolder = new PlayThreadLocal<>();

    public static File createTempFolder() {
        if (Play.tmpDir == null || Play.readOnlyTmp) {
            return null;
        }
        if (tempFolder.get() == null) {
            File uploads = new File(Play.tmpDir, "uploads");
            uploads.mkdirs();
            // PF-278: several JVMs can share this folder, so the name must be one no other JVM picks, and
            // createDirectory, unlike mkdirs, refuses a folder that exists. Not createTempDirectory, whose
            // folder only its owner can read.
            File file = new File(uploads, UUID.randomUUID().toString());
            try {
                Files.createDirectory(file.toPath());
            } catch (IOException e) {
                throw new UnexpectedException(e);
            }
            tempFolder.set(file);
        }
        return tempFolder.get();
    }

    @Override
    public void onInvocationSuccess() {
        File file = tempFolder.get();
        if (file != null) {
            tempFolder.remove();
            try {
                FileUtils.deleteDirectory(file);
            } catch (IOException e) {
            }
        }
    }
}
