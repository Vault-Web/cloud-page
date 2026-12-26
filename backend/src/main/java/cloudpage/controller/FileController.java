package cloudpage.controller;

import cloudpage.dto.ChecksumDto;
import cloudpage.dto.FileResource;
import cloudpage.dto.UploadResultDto;
import cloudpage.exceptions.FileNotFoundException;
import cloudpage.exceptions.StorageQuotaExceededException;
import cloudpage.service.FileService;
import cloudpage.service.ResourceMoveService;
import cloudpage.service.TrashService;
import cloudpage.service.UserService;
import cloudpage.util.FileUtils;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/files")
public class FileController {

  private final FileService fileService;
  private final UserService userService;
  private final ResourceMoveService moveService;
  private final TrashService trashService;

  @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @ApiResponse(responseCode = "200", description = "Upload result")
  @ApiResponse(
      responseCode = "400",
      description = "Invalid upload request or storage quota exceeded",
      content = @Content(mediaType = MediaType.TEXT_PLAIN_VALUE, schema = @Schema(type = "string")),
      headers =
          @Header(
              name = StorageQuotaExceededException.HEADER_NAME,
              description = "Present when the upload exceeds the storage quota",
              schema =
                  @Schema(
                      type = "string",
                      allowableValues = StorageQuotaExceededException.ERROR_CODE)))
  public UploadResultDto uploadFile(
      @RequestParam String folderPath,
      @RequestParam MultipartFile file,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch)
      throws IOException {

    var user = userService.getCurrentUser();

    return fileService.uploadFile(
        user.getRootFolderPath(), folderPath, file, user.getStorageQuotaMb(), ifMatch);
  }

  @GetMapping("/content")
  public ResponseEntity<String> getFileContent(@RequestParam String path) throws IOException {
    var user = userService.getCurrentUser();
    Path fullPath = FileUtils.resolveActivePath(user.getRootFolderPath(), path);

    if (!fullPath.toFile().exists() || !fullPath.toFile().isFile()) {
      throw new FileNotFoundException("File Not Found with path : " + path);
    }

    String content = fileService.readFileContent(user.getRootFolderPath(), path);
    return ResponseEntity.ok(content);
  }

  @DeleteMapping
  public void deleteFile(@RequestParam String filePath) throws IOException {
    var user = userService.getCurrentUser();
    trashService.moveToTrash(user.getRootFolderPath(), user.getId(), filePath);
  }

  @PatchMapping("/move")
  public void renameOrMoveFile(@RequestParam String filePath, @RequestParam String newPath)
      throws IOException {
    var user = userService.getCurrentUser();
    moveService.move(user.getRootFolderPath(), user.getId(), filePath, newPath);
  }

  @GetMapping("/download")
  public ResponseEntity<Resource> downloadFile(@RequestParam String path) throws IOException {
    var user = userService.getCurrentUser();
    Path fullPath = FileUtils.resolveActivePath(user.getRootFolderPath(), path);

    FileResource result = fileService.loadAsResource(fullPath);
    String mimeType = Files.probeContentType(fullPath);
    if (mimeType == null) {
      mimeType = "application/octet-stream";
    }

    return ResponseEntity.ok()
        .eTag(result.getETag())
        .lastModified(result.getLastModified())
        .header(HttpHeaders.CONTENT_TYPE, mimeType)
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename=\"" + Paths.get(path).normalize().getFileName() + "\"")
        .body(result.getResource());
  }

  @GetMapping("/view")
  @ApiResponse(
      responseCode = "200",
      description = "File content",
      content = @Content(mediaType = "*/*", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(
      responseCode = "206",
      description = "Requested byte range",
      content = @Content(mediaType = "*/*", schema = @Schema(type = "string", format = "binary")))
  public ResponseEntity<ResourceRegion> viewFile(
      @RequestParam String path, @RequestHeader HttpHeaders headers) throws IOException {
    var user = userService.getCurrentUser();
    Path fullPath = FileUtils.resolveActivePath(user.getRootFolderPath(), path);

    FileResource result = fileService.loadAsResource(fullPath);
    Resource resource = result.getResource();
    String mimeType = Files.probeContentType(fullPath);
    if (mimeType == null) {
      mimeType = "application/octet-stream";
    }

    long contentLength = resource.contentLength();
    List<HttpRange> ranges = headers.getRange();

    ContentDisposition contentDisposition =
        ContentDisposition.inline()
            .filename(Paths.get(path).normalize().getFileName().toString(), StandardCharsets.UTF_8)
            .build();

    if (!ranges.isEmpty()) {
      HttpRange range = ranges.get(0);
      long rangeStart = range.getRangeStart(contentLength);
      if (rangeStart >= contentLength) {
        return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
            .header(HttpHeaders.CONTENT_RANGE, "bytes */" + contentLength)
            .build();
      }
      long rangeEnd = range.getRangeEnd(contentLength);
      long rangeLength = rangeEnd - rangeStart + 1;

      ResourceRegion region = new ResourceRegion(resource, rangeStart, rangeLength);
      return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
          .eTag(result.getETag())
          .lastModified(result.getLastModified())
          .header(HttpHeaders.ACCEPT_RANGES, "bytes")
          .contentType(MediaType.parseMediaType(mimeType))
          .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition.toString())
          .body(region);
    }

    ResourceRegion fullRegion = new ResourceRegion(resource, 0, contentLength);
    return ResponseEntity.ok()
        .eTag(result.getETag())
        .lastModified(result.getLastModified())
        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
        .contentType(MediaType.parseMediaType(mimeType))
        .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition.toString())
        .body(fullRegion);
  }

  @GetMapping("/checksum")
  public ResponseEntity<ChecksumDto> getFileChecksum(
      @RequestParam String path, @RequestParam(required = false) String expected)
      throws IOException {
    var user = userService.getCurrentUser();
    String checksum = fileService.calculateChecksum(user.getRootFolderPath(), path);
    Boolean match = (expected == null) ? null : checksum.equalsIgnoreCase(expected);
    return ResponseEntity.ok(new ChecksumDto(FileService.CHECKSUM_ALGORITHM, checksum, match));
  }
}
