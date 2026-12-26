package cloudpage;

import static org.assertj.core.api.Assertions.*;

import cloudpage.exceptions.StorageQuotaExceededException;
import cloudpage.model.GuestPermission;
import cloudpage.model.User;
import cloudpage.repository.SecureSendRepository;
import cloudpage.repository.UserRepository;
import cloudpage.service.FileService;
import cloudpage.service.FolderService;
import cloudpage.service.ResourceMoveService;
import cloudpage.service.SecureSendService;
import cloudpage.service.TrashService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:sendquota",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "spring.jpa.show-sql=false",
      "cloudpage.secure-send.max-upload-size=5B"
    })
class SecureSendQuotaTest {
  @Configuration
  @EnableAutoConfiguration
  @Import({
    SecureSendService.class,
    ResourceMoveService.class,
    FileService.class,
    FolderService.class,
    TrashService.class,
    BCryptPasswordEncoder.class
  })
  static class Config {}

  @Autowired SecureSendService service;
  @Autowired SecureSendRepository sends;
  @Autowired UserRepository users;
  @TempDir Path root;
  private Path folder;
  private User owner;
  private String token;
  private String id;

  @BeforeEach
  void setUp() throws IOException {
    folder = Files.createDirectory(root.resolve("shared"));
    owner = new User();
    owner.setId("owner");
    owner.setRootFolderPath(root.toString());
    users.save(owner);
    var link =
        service.create(
            owner,
            "shared",
            Instant.now().plusSeconds(3600),
            null,
            null,
            List.of(
                GuestPermission.VIEW,
                GuestPermission.UPLOAD,
                GuestPermission.REPLACE,
                GuestPermission.RENAME,
                GuestPermission.DELETE));
    token = link.token();
    id = link.secureSend().getId();
  }

  private Long used() {
    return sends.findById(id).orElseThrow().getGuestUploadedBytes();
  }

  private MockMultipartFile file(String name, int size) {
    return new MockMultipartFile("file", name, "application/octet-stream", new byte[size]);
  }

  @Test
  void nullCounterStartsAtZeroAndExactLimitIsAllowed() throws IOException {
    assertThat(used()).isNull();
    service.upload(token, null, file("a", 2));
    service.upload(token, null, file("b", 3));
    assertThat(used()).isEqualTo(5L);
    assertThatThrownBy(() -> service.upload(token, null, file("c", 1)))
        .isInstanceOf(StorageQuotaExceededException.class)
        .hasMessageContaining("link");
    assertThat(Files.size(folder.resolve("b"))).isEqualTo(3);
    assertThat(folder.resolve("c")).doesNotExist();
    assertThat(used()).isEqualTo(5L);
  }

  private void replace(int size) throws IOException {
    String revision = service.guestFileRevision(token, null, "a");
    service.replaceGuestFile(token, null, "a", revision, file("a", size));
  }

  @Test
  void replacementCountsOnlyGrowthAndNeverRefundsSpace() throws IOException {
    Files.write(folder.resolve("a"), new byte[7]);
    replace(11);
    assertThat(used()).isEqualTo(4L);
    assertThatThrownBy(() -> replace(13)).isInstanceOf(StorageQuotaExceededException.class);
    assertThat(Files.size(folder.resolve("a"))).isEqualTo(11);
    replace(1);
    assertThat(used()).isEqualTo(4L);
    service.renameGuestEntry(token, null, "a", "renamed");
    assertThat(used()).isEqualTo(4L);
    service.trashGuestEntry(token, null, "renamed");
    assertThat(folder.resolve("renamed")).doesNotExist();
    assertThat(used()).isEqualTo(4L);
    assertThatThrownBy(() -> service.upload(token, null, file("b", 2)))
        .isInstanceOf(StorageQuotaExceededException.class);
  }

  @Test
  void failedCopyLeavesNoFileOrCharge() throws IOException {
    var broken =
        new MockMultipartFile("file", "a", "text/plain", new byte[3]) {
          @Override
          public InputStream getInputStream() {
            return new InputStream() {
              @Override
              public int read() throws IOException {
                throw new IOException("copy failed");
              }
            };
          }
        };
    assertThatThrownBy(() -> service.upload(token, null, broken)).isInstanceOf(IOException.class);
    assertThat(folder).isEmptyDirectory();
    service.upload(token, null, file("b", 5));
    assertThat(used()).isEqualTo(5L);
  }

  @Test
  void ownerQuotaStillAppliesWithoutDisclosingItsSize() {
    owner.setStorageQuotaMb(0L);
    users.save(owner);
    assertThatThrownBy(() -> service.upload(token, null, file("a", 1)))
        .isInstanceOf(StorageQuotaExceededException.class)
        .hasMessageNotContaining("0 MB");
    assertThat(folder).isEmptyDirectory();
    assertThat(used()).isNull();
  }

  @Test
  void concurrentUploadsShareOneLimit() throws Exception {
    var start = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> tryUpload(start, "a"));
      var second = pool.submit(() -> tryUpload(start, "b"));
      assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
    }
    assertThat(used()).isEqualTo(3L);
    try (var files = Files.list(folder)) {
      assertThat(files).hasSize(1);
    }
  }

  private boolean tryUpload(CyclicBarrier start, String name) throws Exception {
    start.await();
    try {
      service.upload(token, null, file(name, 3));
      return true;
    } catch (StorageQuotaExceededException ex) {
      return false;
    }
  }
}
