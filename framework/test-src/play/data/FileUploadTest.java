package play.data;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.PlayBuilder;
import play.data.parsing.ApacheMultipartParser;
import play.data.parsing.TempFilePlugin;
import play.mvc.Http.Header;
import play.mvc.Http.Request;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FileUploadTest {
  private static final String BOUNDARY = "----pf270";

  @TempDir
  File tmpDir;

  private File savedTmpDir;

  @BeforeEach
  public void installRequest() {
    new PlayBuilder().build();
    savedTmpDir = Play.tmpDir;
    Play.tmpDir = tmpDir;
    @SuppressWarnings("deprecation")
    Request request = new Request();
    request.headers.put("content-type", new Header("content-type", "multipart/form-data; boundary=" + BOUNDARY));
    Request.current.set(request);
  }

  @AfterEach
  public void removeRequest() {
    new TempFilePlugin().onInvocationSuccess();
    Request.current.remove();
    Play.tmpDir = savedTmpDir;
  }

  @Test
  public void sizeIsNullForMissingFile() {
    assertNull(new FileUpload().getSize());
  }

  @Test
  public void twoPartsWithTheSameFieldAndFileNameKeepTheirOwnBytes() {
    List<Upload> uploads = parse(part("files", "image.png", "first image"), part("files", "image.png", "second image"));

    assertEquals(List.of("first image", "second image"), uploads.stream().map(FileUploadTest::text).toList());
    assertEquals(List.of("image.png", "image.png"), uploads.stream().map(u -> u.asFile().getName()).toList());
    assertEquals(List.of("image.png", "image.png"), uploads.stream().map(Upload::getFileName).toList());
  }

  @Test
  public void anUploadIsSavedInsideTheRequestFolderUnderItsOriginalName() {
    Upload upload = parse(part("files", "report.pdf", "the report")).getFirst();

    assertInstanceOf(FileUpload.class, upload);
    assertEquals("report.pdf", upload.asFile().getName());
    assertTrue(upload.asFile().toPath().startsWith(TempFilePlugin.createTempFolder().toPath()));
    assertArrayEquals("the report".getBytes(StandardCharsets.UTF_8), upload.asBytes());
  }

  @Test
  public void aFieldNameThatClimbsOutOfTheRequestFolderCreatesNothingOutsideIt() {
    Upload upload = parse(part("..", "escape.txt", "payload")).getFirst();

    assertInstanceOf(MemoryUpload.class, upload);
    File[] uploadsDir = new File(tmpDir, "uploads").listFiles();
    assertEquals(List.of(TempFilePlugin.createTempFolder().getName()),
        List.of(uploadsDir).stream().map(File::getName).toList());
  }

  private static String part(String field, String fileName, String content) {
    return "--" + BOUNDARY + "\r\n"
        + "Content-Disposition: form-data; name=\"" + field + "\"; filename=\"" + fileName + "\"\r\n"
        + "Content-Type: application/octet-stream\r\n"
        + "\r\n"
        + content + "\r\n";
  }

  @SuppressWarnings("unchecked")
  private static List<Upload> parse(String... parts) {
    String body = String.join("", parts) + "--" + BOUNDARY + "--\r\n";
    new ApacheMultipartParser().parse(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    return (List<Upload>) Request.current().args.get("__UPLOADS");
  }

  private static String text(Upload upload) {
    return new String(upload.asBytes(), StandardCharsets.UTF_8);
  }
}
