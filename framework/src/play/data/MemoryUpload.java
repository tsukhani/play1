package play.data;

import java.io.File;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import org.apache.commons.fileupload.FileItem;
import play.exceptions.UnexpectedException;

public class MemoryUpload implements Upload {

    private final byte[] content;
    private final String contentType;
    private final String fileName;
    private final String fieldName;

    public MemoryUpload(FileItem fileItem) {
        // PF-279: read now, because ApacheMultipartParser deletes a spilled part's file before the action runs.
        // The item is not kept: one that was never spilled holds its bytes too.
        content = fileItem.get();
        contentType = fileItem.getContentType();
        fileName = fileItem.getName();
        fieldName = fileItem.getFieldName();
        if (content == null) {
            throw new UnexpectedException("Cannot read the uploaded file " + fileName);
        }
    }

    @Override
    public File asFile() {
        throw new UnsupportedOperationException();
    }

    @Override
    public byte[] asBytes() {
        return content;
    }

    @Override
    public InputStream asStream() {
        return new ByteArrayInputStream(content);
    }

    @Override
    public String getContentType() {
        return contentType;
    }

    @Override
    public String getFileName() {
        return fileName;
    }

    @Override
    public String getFieldName() {
        return fieldName;
    }

    @Override
    public Long getSize() {
        return (long) content.length;
    }

    @Override
    public boolean isInMemory() {
        return true;
    }

}
