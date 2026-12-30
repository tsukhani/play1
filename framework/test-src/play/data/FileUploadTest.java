package play.data;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.PlayBuilder;
import play.PlayPlugin;
import play.data.parsing.ApacheMultipartParser;
import play.data.parsing.DataParser;
import play.data.parsing.TempFilePlugin;
import play.mvc.Http.Header;
import play.mvc.Http.Request;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
    Request.current.set(multipartRequest());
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

  /** PF-278: each JVM counts from 0, so names made of the clock and a counter meet within one millisecond. */
  @Test
  public void twoJvmsNeverGiveTheirRequestsTheSameFolder() throws Exception {
    Jvm one = new Jvm();
    Jvm other = new Jvm();
    for (int round = 0; round < 200; round++) {
      File folder = one.createTempFolder();
      File otherFolder = other.createTempFolder();

      assertNotEquals(folder, otherFolder);
      assertEquals(folder, one.createTempFolder(), "the parts of one request share its folder");
      one.endRequest();
      assertFalse(folder.exists());
      assertTrue(otherFolder.isDirectory());
      other.endRequest();
    }
  }

  /** PF-278: a part above upload.threshold is written to a file in tmp/ first; the other JVM's arrives meanwhile. */
  @Test
  public void twoJvmsSpillingAPartAtTheSameTimeKeepTheirOwnBytes() throws Exception {
    Jvm one = new Jvm();
    Jvm other = new Jvm();
    String content = "1".repeat(200_000);
    String otherContent = "2".repeat(200_000);
    List<Upload> otherUploads = new ArrayList<>();

    InputStream body = new FilterInputStream(body(part("files", "image.png", content))) {
      private int count;

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        if (count > 100_000 && otherUploads.isEmpty()) {
          Request request = Request.current();
          Request.current.set(multipartRequest());
          otherUploads.addAll(parse(other.parser(), body(part("files", "image.png", otherContent))));
          Request.current.set(request);
        }
        int read = super.read(b, off, len);
        count += read;
        return read;
      }
    };
    Upload upload = parse(one.parser(), body).getFirst();

    assertEquals("FileUpload", upload.getClass().getSimpleName());
    assertEquals("FileUpload", otherUploads.getFirst().getClass().getSimpleName());
    assertTrue(content.equals(text(upload)), "the first JVM's upload holds its own bytes");
    assertTrue(otherContent.equals(text(otherUploads.getFirst())), "the other JVM's upload holds its own bytes");
    one.endRequest();
    other.endRequest();
  }

  @Test
  public void anUploadStaysInMemoryWithoutATempFolder() {
    Play.tmpDir = null;
    Upload upload = parse(part("files", "report.pdf", "the report")).getFirst();

    assertInstanceOf(MemoryUpload.class, upload);
    assertEquals("the report", text(upload));
  }

  @Test
  public void anUploadStaysInMemoryWhenItsFolderCannotBeCreated() throws Exception {
    Files.writeString(tmpDir.toPath().resolve("uploads"), "a file where the folder would be");
    Upload upload = parse(part("files", "report.pdf", "the report")).getFirst();

    assertInstanceOf(MemoryUpload.class, upload);
    assertEquals("the report", text(upload));
  }

  /** The upload classes as another JVM has them: loaded again, with static counters of their own. */
  private static final class Jvm extends ClassLoader {
    Jvm() {
      super(FileUploadTest.class.getClassLoader());
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      boolean own = name.startsWith("play.data.parsing.") || name.equals("play.data.FileUpload");
      if (!own || name.equals("play.data.parsing.DataParser")) {
        return super.loadClass(name, resolve);
      }
      Class<?> loaded = findLoadedClass(name);
      if (loaded != null) {
        return loaded;
      }
      try (InputStream in = getResourceAsStream(name.replace('.', '/') + ".class")) {
        byte[] code = in.readAllBytes();
        return defineClass(name, code, 0, code.length);
      } catch (IOException e) {
        throw new ClassNotFoundException(name, e);
      }
    }

    DataParser parser() {
      try {
        return (DataParser) loadClass("play.data.parsing.ApacheMultipartParser").getConstructor().newInstance();
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    }

    File createTempFolder() throws ReflectiveOperationException {
      return (File) loadClass("play.data.parsing.TempFilePlugin").getMethod("createTempFolder").invoke(null);
    }

    void endRequest() throws ReflectiveOperationException {
      ((PlayPlugin) loadClass("play.data.parsing.TempFilePlugin").getConstructor().newInstance()).onInvocationSuccess();
    }
  }

  private static Request multipartRequest() {
    @SuppressWarnings("deprecation")
    Request request = new Request();
    request.headers.put("content-type", new Header("content-type", "multipart/form-data; boundary=" + BOUNDARY));
    return request;
  }

  private static String part(String field, String fileName, String content) {
    return "--" + BOUNDARY + "\r\n"
        + "Content-Disposition: form-data; name=\"" + field + "\"; filename=\"" + fileName + "\"\r\n"
        + "Content-Type: application/octet-stream\r\n"
        + "\r\n"
        + content + "\r\n";
  }

  private static InputStream body(String... parts) {
    String body = String.join("", parts) + "--" + BOUNDARY + "--\r\n";
    return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
  }

  private static List<Upload> parse(String... parts) {
    return parse(new ApacheMultipartParser(), body(parts));
  }

  @SuppressWarnings("unchecked")
  private static List<Upload> parse(DataParser parser, InputStream body) {
    parser.parse(body);
    return (List<Upload>) Request.current().args.get("__UPLOADS");
  }

  private static String text(Upload upload) {
    return new String(upload.asBytes(), StandardCharsets.UTF_8);
  }
}
