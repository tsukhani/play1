package play.data;

import org.apache.commons.fileupload.FileItem;
import org.apache.commons.io.FilenameUtils;
import play.data.parsing.TempFilePlugin;
import play.exceptions.UnexpectedException;
import play.libs.Files;
import play.libs.IO;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.util.concurrent.atomic.AtomicLong;

import static java.nio.charset.StandardCharsets.UTF_8;

public class FileUpload implements Upload {

    private static final AtomicLong partFolders = new AtomicLong();

    /** What the common file systems take in one name: 255 bytes on Linux, 255 characters on macOS and Windows. */
    private static final int MAX_NAME_BYTES = 255;

    FileItem fileItem;
    File defaultFile;

    public FileUpload() {
        // Left empty
    }

    public FileUpload(FileItem fileItem) {
        this.fileItem = fileItem;
        File tmp = TempFilePlugin.createTempFolder();
        // Check that the file has a name to avoid to override the field folder
        if (fileItem.getName().trim().length() > 0) {
            // A folder per part: parts of one request can share a field and a file name (a browser names
            // every pasted image image.png), and one path for both let the last part overwrite the others.
            defaultFile = new File(tmp, FilenameUtils.getName(fileItem.getFieldName()) + File.separator
                    + partFolders.getAndIncrement() + File.separator + nameOnDisk(FilenameUtils.getName(fileItem.getName())));
            try {
                // Compare as Paths, not as strings. The temp folder is named
                // "<uuid>" (TempFilePlugin.createTempFolder), so a String
                // prefix check also accepts the sibling "<uuid>EVIL" — reachable
                // because FilenameUtils.getName("..") returns "..", letting a crafted field
                // name climb one level back into uploads/. Path.startsWith compares whole
                // name elements, so a sibling no longer satisfies it.
                if (!defaultFile.getCanonicalFile().toPath().startsWith(tmp.getCanonicalFile().toPath())) {
                    throw new IOException("Temp file try to override existing file?");
                }
                defaultFile.getParentFile().mkdirs();
                fileItem.write(defaultFile);
            } catch (Exception e) {
                throw new IllegalStateException("Error when trying to write to file " + defaultFile.getAbsolutePath(), e);
            }
        }
    }

    /**
     * PF-279: a name too long for the disk is cut, whole characters at a time, before its extension. The part would
     * otherwise end in a MemoryUpload, which has no File to give. {@link #getFileName()} keeps the full name.
     */
    static String nameOnDisk(String name) {
        if (name.getBytes(UTF_8).length <= MAX_NAME_BYTES) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String extension = dot > 0 ? name.substring(dot) : "";
        if (extension.getBytes(UTF_8).length >= MAX_NAME_BYTES) {
            extension = "";
        }
        // The encoder stops at the last character that fits whole
        CharBuffer start = CharBuffer.wrap(name, 0, name.length() - extension.length());
        UTF_8.newEncoder().encode(start, ByteBuffer.allocate(MAX_NAME_BYTES - extension.getBytes(UTF_8).length), true);
        return name.substring(0, start.position()) + extension;
    }

    @Override
    public File asFile() {
        return defaultFile;
    }

    public File asFile(File file) {
        try {
            Files.copy(defaultFile, file);
            return file;
        } catch (Exception ex) {
            throw new UnexpectedException(ex);
        }
    }

    public File asFile(String name) {
        return asFile(new File(name));
    }

    @Override
    public byte[] asBytes() {
        return IO.readContent(defaultFile);
    }

    @Override
    public InputStream asStream() {
        try {
            return new FileInputStream(defaultFile);
        } catch (IOException ex) {
            throw new UnexpectedException(ex);
        }
    }

    @Override
    public String getContentType() {
        return fileItem.getContentType();
    }

    @Override
    public String getFileName() {
        return fileItem.getName();
    }

    @Override
    public String getFieldName() {
        return fileItem.getFieldName();
    }

    @Override
    public Long getSize() {
        return defaultFile == null ? null : defaultFile.length();
    }

    @Override
    public boolean isInMemory() {
        return fileItem.isInMemory();
    }
}
