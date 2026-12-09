package cloudpage.controller;

import cloudpage.dto.CreateSecureSendRequest;
import cloudpage.dto.CreatedSecureSend;
import cloudpage.dto.FolderContentItemDto;
import cloudpage.dto.GuestPermissionsRequest;
import cloudpage.dto.PublicSecureSendDto;
import cloudpage.dto.SecureSendDto;
import cloudpage.dto.SecureSendEventDto;
import cloudpage.dto.SecureSendResource;
import cloudpage.dto.SharedFolderResource;
import cloudpage.service.FolderService;
import cloudpage.service.SecureSendService;
import cloudpage.service.UserService;
import jakarta.validation.Valid;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api")
public class SecureSendController {

  public static final String PASSWORD_HEADER = "X-Secure-Send-Password";

  private static final String LANDING_PATH = "/s/{token}";
  private final SecureSendService secureSendService;
  private final UserService userService;
  private final FolderService folderService;

  /**
   * Public origin of the site that serves the share landing page, for example {@code
   * https://example.com}. A share link points at that page rather than at this API, so the
   * recipient can be told what they are about to download and be asked for a password. The incoming
   * request only carries the internal path behind the reverse proxy and cannot be used for this.
   * Left empty the origin is derived from the request, which is correct for local development.
   */
  @Value("${cloudpage.share.public-base-url:}")
  private String publicBaseUrl;

  @PostMapping("/secure-sends")
  public ResponseEntity<SecureSendDto> create(@Valid @RequestBody CreateSecureSendRequest request)
      throws IOException {
    var owner = userService.getCurrentUser();
    CreatedSecureSend created;
    if (request.getPermissions() != null) {
      created =
          secureSendService.create(
              owner,
              request.getFilePath(),
              request.getExpiresAt(),
              request.getPassword(),
              request.getMode(),
              request.getPermissions());
    } else if (request.getMode() != null) {
      created =
          secureSendService.create(
              owner,
              request.getFilePath(),
              request.getExpiresAt(),
              request.getPassword(),
              request.getMode());
    } else {
      created =
          secureSendService.create(
              owner, request.getFilePath(), request.getExpiresAt(), request.getPassword());
    }
    return ResponseEntity.ok(
        secureSendService.toDto(created.secureSend(), buildShareUrl(created.token())));
  }

  private String buildShareUrl(String token) {
    UriComponentsBuilder base =
        publicBaseUrl == null || publicBaseUrl.isBlank()
            ? ServletUriComponentsBuilder.fromCurrentContextPath()
            : UriComponentsBuilder.fromUriString(publicBaseUrl.replaceAll("/+$", ""));
    return base.path(LANDING_PATH).buildAndExpand(token).toUriString();
  }

  @GetMapping("/secure-sends")
  public List<SecureSendDto> list() {
    return secureSendService.list(userService.getCurrentUser().getId());
  }

  @DeleteMapping("/secure-sends/{id}")
  public ResponseEntity<Void> revoke(@PathVariable String id) {
    secureSendService.revoke(userService.getCurrentUser().getId(), id);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/secure-sends/{id}/reactivate")
  public ResponseEntity<Void> reactivate(@PathVariable String id) {
    secureSendService.reactivate(userService.getCurrentUser().getId(), id);
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/secure-sends/{id}/permanent")
  public ResponseEntity<Void> delete(@PathVariable String id) {
    secureSendService.delete(userService.getCurrentUser().getId(), id);
    return ResponseEntity.noContent().build();
  }

  @PatchMapping("/secure-sends/{id}/permissions")
  public ResponseEntity<Void> updateGuestPermissions(
      @PathVariable String id, @Valid @RequestBody GuestPermissionsRequest request) {
    secureSendService.updatePermissions(
        userService.getCurrentUser().getId(), id, request.permissions());
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/secure-sends/{id}/activity")
  public List<SecureSendEventDto> activity(@PathVariable String id) {
    return secureSendService.activity(userService.getCurrentUser().getId(), id);
  }

  @PostMapping("/public/secure-sends/{token}/open")
  public ResponseEntity<Void> open(
      @PathVariable String token,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password) {
    secureSendService.open(token, password);
    return ResponseEntity.noContent().build();
  }

  @PostMapping(
      value = "/public/secure-sends/{token}/upload",
      consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<Void> upload(
      @PathVariable String token,
      @RequestParam MultipartFile file,
      @RequestParam(defaultValue = "") String path,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password)
      throws IOException {
    secureSendService.upload(token, password, path, file);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/public/secure-sends/{token}/folder")
  public ResponseEntity<Void> createGuestFolder(
      @PathVariable String token,
      @RequestParam(defaultValue = "") String path,
      @RequestParam String name,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password)
      throws IOException {
    secureSendService.createGuestFolder(token, password, path, name);
    return ResponseEntity.noContent().build();
  }

  @PatchMapping("/public/secure-sends/{token}/entry")
  public ResponseEntity<Void> renameGuestEntry(
      @PathVariable String token,
      @RequestParam String path,
      @RequestParam String name,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password)
      throws IOException {
    secureSendService.renameGuestEntry(token, password, path, name);
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/public/secure-sends/{token}/entry")
  public ResponseEntity<Void> trashGuestEntry(
      @PathVariable String token,
      @RequestParam String path,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password)
      throws IOException {
    secureSendService.trashGuestEntry(token, password, path);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/public/secure-sends/{token}/revision")
  public ResponseEntity<Void> guestRevision(
      @PathVariable String token,
      @RequestParam String path,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password)
      throws IOException {
    return ResponseEntity.noContent()
        .eTag(secureSendService.guestFileRevision(token, password, path))
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .build();
  }

  @PutMapping(
      value = "/public/secure-sends/{token}/file",
      consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<Void> replaceGuestFile(
      @PathVariable String token,
      @RequestParam String path,
      @RequestParam MultipartFile file,
      @RequestHeader(HttpHeaders.IF_MATCH) String revision,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password)
      throws IOException {
    secureSendService.replaceGuestFile(token, password, path, revision, file);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/public/secure-sends/{token}/meta")
  public PublicSecureSendDto describe(@PathVariable String token) {
    return secureSendService.describe(token);
  }

  /**
   * Lists one level of a folder link so the recipient can navigate it. {@code path} is relative to
   * the shared folder; empty is the folder itself.
   */
  @GetMapping("/public/secure-sends/{token}/content")
  public List<FolderContentItemDto> content(
      @PathVariable String token,
      @RequestParam(required = false, defaultValue = "") String path,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password)
      throws IOException {
    return secureSendService.listFolder(token, password, path);
  }

  @GetMapping("/public/secure-sends/{token}")
  public ResponseEntity<Resource> download(
      @PathVariable String token,
      @RequestParam(required = false, defaultValue = "") String path,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password)
      throws IOException {
    return fileResponse(secureSendService.resolve(token, password, path), true);
  }

  /** Serves supported types inline for the guest preview. */
  @GetMapping("/public/secure-sends/{token}/view")
  public ResponseEntity<Resource> view(
      @PathVariable String token,
      @RequestParam(required = false, defaultValue = "") String path,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password)
      throws IOException {
    return fileResponse(secureSendService.preview(token, password, path), false);
  }

  /** Streams a folder link, or one folder inside it, as a ZIP archive. */
  @GetMapping("/public/secure-sends/{token}/download-folder")
  public ResponseEntity<StreamingResponseBody> downloadFolder(
      @PathVariable String token,
      @RequestParam(required = false, defaultValue = "") String path,
      @RequestHeader(value = PASSWORD_HEADER, required = false) String password) {
    SharedFolderResource result = secureSendService.resolveFolderArchive(token, password, path);
    String folderName = result.folder().getFileName().toString();
    StreamingResponseBody body =
        output ->
            folderService.writeFolderArchive(
                result.ownerRoot().toString(), result.folder(), output);
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("application/zip"))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(folderName + ".zip", StandardCharsets.UTF_8)
                .build()
                .toString())
        .body(body);
  }

  private ResponseEntity<Resource> fileResponse(SecureSendResource result, boolean attachment)
      throws IOException {
    String mimeType = SecureSendService.mediaTypeOf(result.getPath());
    if (mimeType == null) {
      mimeType = "application/octet-stream";
    }
    String disposition =
        (attachment || !SecureSendService.supportsInlinePreview(mimeType)
                ? ContentDisposition.attachment()
                : ContentDisposition.inline())
            .filename(result.getPath().getFileName().toString(), StandardCharsets.UTF_8)
            .build()
            .toString();

    return ResponseEntity.ok()
        .eTag(result.getFileResource().getETag())
        .lastModified(result.getFileResource().getLastModified())
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header("X-Content-Type-Options", "nosniff")
        .header(HttpHeaders.CONTENT_TYPE, mimeType)
        .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
        .body(result.getFileResource().getResource());
  }
}
