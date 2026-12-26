package cloudpage.controller;

import cloudpage.dto.FolderContentItemDto;
import cloudpage.dto.FolderDto;
import cloudpage.dto.PageResponseDto;
import cloudpage.dto.SearchFilter;
import cloudpage.dto.SearchResult;
import cloudpage.dto.StorageQuotaDto;
import cloudpage.service.FolderService;
import cloudpage.service.ResourceMoveService;
import cloudpage.service.TrashService;
import cloudpage.service.UserService;
import cloudpage.util.FileUtils;
import cloudpage.util.StorageQuotaLock;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/folders")
public class FolderController {

  private static final int MAX_SEARCH_RESULTS = 100;
  private final FolderService folderService;
  private final UserService userService;
  private final ResourceMoveService moveService;
  private final TrashService trashService;

  @GetMapping
  public FolderDto getUserRootFolder(
      @RequestParam(required = false, defaultValue = "false") boolean includeChildCounts)
      throws IOException {
    var user = userService.getCurrentUser();
    return folderService.getFolderTree(user.getRootFolderPath(), includeChildCounts);
  }

  @GetMapping(value = "/content", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "getFolderContent",
      summary = "List a page from the current user's folder")
  @ApiResponse(responseCode = "200", description = "Page of folder entries")
  @ApiResponse(
      responseCode = "400",
      description = "Invalid path or pagination parameters",
      content = @Content)
  @ApiResponse(
      responseCode = "401",
      description = "Missing or invalid bearer token",
      content = @Content)
  @ApiResponse(responseCode = "404", description = "Folder not found", content = @Content)
  @ApiResponse(
      responseCode = "429",
      description = "Listing rate limit exceeded",
      content = @Content)
  public PageResponseDto<FolderContentItemDto> getFolderContent(
      @RequestParam(required = false, defaultValue = "") String path,
      @Parameter(
              description = "Zero-based page index",
              schema = @Schema(type = "integer", format = "int32", minimum = "0"))
          @RequestParam
          int page,
      @Parameter(
              description = "Requested entries per page",
              schema = @Schema(type = "integer", format = "int32", minimum = "1"))
          @RequestParam
          int size,
      @RequestParam(required = false) String sort,
      @RequestParam(required = false, defaultValue = "true") boolean includeDirectorySizes,
      @RequestParam(required = false, defaultValue = "false") boolean includeDuplicates)
      throws IOException {
    if (page < 0) {
      throw new IllegalArgumentException("page must be greater than or equal to 0");
    }
    if (size <= 0) {
      throw new IllegalArgumentException("size must be greater than 0");
    }

    var user = userService.getCurrentUser();
    if (includeDuplicates) {
      return folderService.getFolderContentPage(
          user.getRootFolderPath(), path, page, size, sort, includeDirectorySizes, true);
    }
    return folderService.getFolderContentPage(
        user.getRootFolderPath(), path, page, size, sort, includeDirectorySizes);
  }

  @GetMapping("/size")
  public long getFolderSize(@RequestParam(required = false, defaultValue = "") String path)
      throws IOException {
    var user = userService.getCurrentUser();
    return folderService.getDirectorySize(user.getRootFolderPath(), path);
  }

  @GetMapping(value = "/quota", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(summary = "Get the current user's active storage usage and limit")
  @ApiResponse(responseCode = "200", description = "Storage usage and limit in bytes")
  @ApiResponse(
      responseCode = "401",
      description = "Missing or invalid bearer token",
      content = @Content)
  @ApiResponse(
      responseCode = "429",
      description = "Listing rate limit exceeded",
      content = @Content)
  public StorageQuotaDto getStorageQuota() throws IOException {
    var user = userService.getCurrentUser();
    Path root = Path.of(user.getRootFolderPath());
    long usedBytes =
        Files.exists(root)
            ? StorageQuotaLock.withLockResult(root, () -> FileUtils.calculateDirectorySize(root))
            : 0;
    Long quotaMb = user.getStorageQuotaMb();
    return new StorageQuotaDto(
        usedBytes, quotaMb == null ? null : FileUtils.storageQuotaBytes(quotaMb));
  }

  @GetMapping("/path")
  public FolderDto getFolderByPath(
      @RequestParam String path,
      @RequestParam(required = false, defaultValue = "false") boolean includeChildCounts)
      throws IOException {
    var user = userService.getCurrentUser();
    return folderService.getFolderTree(user.getRootFolderPath(), path, includeChildCounts);
  }

  @GetMapping("/download")
  @Operation(operationId = "downloadFolderArchive")
  @ApiResponse(
      responseCode = "200",
      description = "Folder ZIP archive",
      content =
          @Content(
              mediaType = "application/zip",
              schema = @Schema(type = "string", format = "binary")))
  public ResponseEntity<StreamingResponseBody> downloadFolder(
      @RequestParam(required = false, defaultValue = "") String path) throws IOException {
    var user = userService.getCurrentUser();
    Path folder = folderService.resolveArchiveFolder(user.getRootFolderPath(), path);
    String folderName =
        folder.getFileName() == null || folder.getFileName().toString().isBlank()
            ? "files"
            : folder.getFileName().toString();
    String archiveName = folderName + ".zip";
    StreamingResponseBody body =
        output -> folderService.writeFolderArchive(user.getRootFolderPath(), folder, output);

    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("application/zip"))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(archiveName, StandardCharsets.UTF_8)
                .build()
                .toString())
        .body(body);
  }

  @PostMapping
  public FolderDto createFolder(
      @RequestParam String parentPath,
      @RequestParam String name,
      @RequestParam(required = false, defaultValue = "false") boolean includeChildCounts)
      throws IOException {
    var user = userService.getCurrentUser();
    folderService.createFolder(user.getRootFolderPath(), parentPath, name);
    return folderService.getFolderTree(user.getRootFolderPath(), includeChildCounts);
  }

  @DeleteMapping
  public FolderDto deleteFolder(
      @RequestParam String folderPath,
      @RequestParam(required = false, defaultValue = "false") boolean includeChildCounts)
      throws IOException {
    var user = userService.getCurrentUser();
    trashService.moveFolderToTrash(user.getRootFolderPath(), user.getId(), folderPath);
    return folderService.getFolderTree(user.getRootFolderPath(), includeChildCounts);
  }

  @PatchMapping
  public FolderDto renameOrMoveFolder(
      @RequestParam String folderPath,
      @RequestParam String newPath,
      @RequestParam(required = false, defaultValue = "false") boolean includeChildCounts)
      throws IOException {
    var user = userService.getCurrentUser();
    moveService.move(user.getRootFolderPath(), user.getId(), folderPath, newPath);
    return folderService.getFolderTree(user.getRootFolderPath(), includeChildCounts);
  }

  @GetMapping("/search")
  public ResponseEntity<List<SearchResult>> searchInFolder(
      @RequestParam String folderPath,
      @RequestParam String query,
      @RequestParam(defaultValue = "20") int maxResults,
      @RequestParam(defaultValue = "60") int minScore,
      SearchFilter filter)
      throws IOException {
    if (query == null || query.isBlank()) {
      return ResponseEntity.badRequest().build();
    }
    if (maxResults < 0) {
      return ResponseEntity.badRequest().build();
    }
    int validatedMinScore = Math.max(0, Math.min(100, minScore));
    int validatedMaxResults = Math.min(maxResults, MAX_SEARCH_RESULTS);
    var user = userService.getCurrentUser();
    return ResponseEntity.ok(
        folderService.searchInFolder(
            user.getRootFolderPath(),
            folderPath,
            query,
            validatedMaxResults,
            validatedMinScore,
            filter));
  }
}
