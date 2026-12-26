package cloudpage.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cloudpage.dto.FolderContentItemDto;
import cloudpage.dto.FolderDto;
import cloudpage.dto.PageResponseDto;
import cloudpage.dto.SearchFilter;
import cloudpage.dto.SearchResult;
import cloudpage.exceptions.InvalidPathException;
import cloudpage.model.User;
import cloudpage.ratelimit.RateLimitFilter;
import cloudpage.security.JwtAuthFilter;
import cloudpage.security.JwtUtil;
import cloudpage.service.FolderService;
import cloudpage.service.ResourceMoveService;
import cloudpage.service.TrashService;
import cloudpage.service.UserService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@WebMvcTest(FolderController.class)
@AutoConfigureMockMvc(addFilters = false)
class FolderControllerTest {

  private static final long FIXED_TIME = 1742824800000L;

  @Autowired private MockMvc mockMvc;

  @MockitoBean private FolderService folderService;
  @MockitoBean private ResourceMoveService moveService;
  @MockitoBean private UserService userService;
  @MockitoBean private TrashService trashService;
  @MockitoBean private JwtAuthFilter jwtAuthFilter;
  @MockitoBean private JwtUtil jwtUtil;
  @MockitoBean private RateLimitFilter rateLimitFilter;

  @TempDir Path tempDir;

  private User testUser;
  private FolderDto rootFolder;

  @BeforeEach
  void setUp() {
    testUser = new User();
    testUser.setId("user-1");
    testUser.setUsername("testuser");
    testUser.setRootFolderPath(tempDir.toString());
    when(userService.getCurrentUser()).thenReturn(testUser);

    rootFolder =
        new FolderDto(
            "root",
            tempDir.toString(),
            Collections.emptyList(),
            Collections.emptyList(),
            FIXED_TIME);
  }

  // ── GET /api/folders ─────────────────────────────────────────────────────

  @Test
  void getUserRootFolder_returnsRootFolderDto() throws Exception {
    when(folderService.getFolderTree(tempDir.toString(), false)).thenReturn(rootFolder);

    mockMvc
        .perform(get("/api/folders"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("root"))
        .andExpect(jsonPath("$.folders").isArray())
        .andExpect(jsonPath("$.files").isArray());
  }

  @Test
  void getStorageQuota_countsActiveFilesInTheCurrentUsersRoot() throws Exception {
    testUser.setStorageQuotaMb(2L);
    Path documents = Files.createDirectory(tempDir.resolve("documents"));
    Path trash = Files.createDirectory(tempDir.resolve(".trash"));
    Files.writeString(tempDir.resolve("index.txt"), "index");
    Files.writeString(documents.resolve("notes.txt"), "notes");
    Files.writeString(trash.resolve("discarded.txt"), "this file should not count");

    mockMvc
        .perform(get("/api/folders/quota").param("path", ".trash"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.usedBytes").value(10))
        .andExpect(jsonPath("$.quotaBytes").value(2 * 1024 * 1024));
  }

  @Test
  void getStorageQuota_returnsExplicitNullForUnlimitedStorage() throws Exception {
    mockMvc
        .perform(get("/api/folders/quota"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.usedBytes").value(0))
        .andExpect(jsonPath("$.quotaBytes").hasJsonPath())
        .andExpect(jsonPath("$.quotaBytes").value(nullValue()));
  }

  @Test
  void getStorageQuota_preservesAnExplicitZeroLimit() throws Exception {
    testUser.setStorageQuotaMb(0L);
    testUser.setRootFolderPath(tempDir.resolve("missing-root").toString());

    mockMvc
        .perform(get("/api/folders/quota"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.usedBytes").value(0))
        .andExpect(jsonPath("$.quotaBytes").value(0));
  }

  // ── GET /api/folders/path ────────────────────────────────────────────────

  @Test
  void getFolderByPath_validPath_returnsSubfolderDto() throws Exception {
    FolderDto subFolder =
        new FolderDto(
            "docs",
            tempDir.resolve("docs").toString(),
            Collections.emptyList(),
            Collections.emptyList(),
            FIXED_TIME);
    when(folderService.getFolderTree(tempDir.toString(), "docs", false)).thenReturn(subFolder);

    mockMvc
        .perform(get("/api/folders/path").param("path", "docs"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("docs"))
        .andExpect(jsonPath("$.lastModifiedAt").value(FIXED_TIME));
  }

  @Test
  void downloadFolder_returnsStreamingZipWithArchiveName() throws Exception {
    Path folder = Files.createDirectory(tempDir.resolve("photos"));
    when(folderService.resolveArchiveFolder(tempDir.toString(), "photos")).thenReturn(folder);

    MvcResult result =
        mockMvc
            .perform(get("/api/folders/download").param("path", "photos"))
            .andExpect(request().asyncStarted())
            .andReturn();

    mockMvc
        .perform(asyncDispatch(result))
        .andExpect(status().isOk())
        .andExpect(content().contentType("application/zip"))
        .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, containsString("photos.zip")));
    verify(folderService).writeFolderArchive(eq(tempDir.toString()), eq(folder), any());
  }

  @Test
  void getFolderByPath_invalidPath_returns400() throws Exception {
    when(folderService.getFolderTree(tempDir.toString(), "../../evil", false))
        .thenThrow(new InvalidPathException("Access outside the user's root folder is forbidden"));

    mockMvc
        .perform(get("/api/folders/path").param("path", "../../evil"))
        .andExpect(status().isBadRequest());
  }

  // ── POST /api/folders ────────────────────────────────────────────────────

  @Test
  void createFolder_validRequest_returnsUpdatedTree() throws Exception {
    when(folderService.createFolder(tempDir.toString(), "docs", "newDir"))
        .thenReturn(tempDir.resolve("docs/newDir"));
    when(folderService.getFolderTree(tempDir.toString(), false)).thenReturn(rootFolder);

    mockMvc
        .perform(post("/api/folders").param("parentPath", "docs").param("name", "newDir"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("root"));

    verify(folderService).createFolder(tempDir.toString(), "docs", "newDir");
    verify(folderService).getFolderTree(tempDir.toString(), false);
  }

  @Test
  void createFolder_includeChildCountsTrue_passesFlagToTreeResponse() throws Exception {
    when(folderService.createFolder(tempDir.toString(), "docs", "newDir"))
        .thenReturn(tempDir.resolve("docs/newDir"));
    when(folderService.getFolderTree(tempDir.toString(), true)).thenReturn(rootFolder);

    mockMvc
        .perform(
            post("/api/folders")
                .param("parentPath", "docs")
                .param("name", "newDir")
                .param("includeChildCounts", "true"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("root"));

    verify(folderService).getFolderTree(tempDir.toString(), true);
  }

  @Test
  void createFolder_missingParams_returns400() throws Exception {
    mockMvc.perform(post("/api/folders")).andExpect(status().isBadRequest());
  }

  // ── DELETE /api/folders ──────────────────────────────────────────────────

  @Test
  void deleteFolder_validRequest_returnsUpdatedTree() throws Exception {
    when(folderService.getFolderTree(tempDir.toString(), false)).thenReturn(rootFolder);

    mockMvc
        .perform(delete("/api/folders").param("folderPath", "oldDir"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("root"));

    verify(trashService).moveFolderToTrash(tempDir.toString(), "user-1", "oldDir");
    verify(folderService).getFolderTree(tempDir.toString(), false);
  }

  @Test
  void deleteFolder_includeChildCountsTrue_passesFlagToTreeResponse() throws Exception {
    when(folderService.getFolderTree(tempDir.toString(), true)).thenReturn(rootFolder);

    mockMvc
        .perform(
            delete("/api/folders")
                .param("folderPath", "oldDir")
                .param("includeChildCounts", "true"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("root"));

    verify(trashService).moveFolderToTrash(tempDir.toString(), "user-1", "oldDir");
    verify(folderService).getFolderTree(tempDir.toString(), true);
  }

  // ── PATCH /api/folders ───────────────────────────────────────────────────

  @Test
  void renameOrMoveFolder_occupiedDestination_returns409WithoutChangingFolders() throws Exception {
    Path source = Files.createDirectory(tempDir.resolve("source"));
    Path target = Files.createDirectory(tempDir.resolve("target"));
    Files.writeString(source.resolve("data.txt"), "source bytes");
    Files.writeString(target.resolve("data.txt"), "destination bytes");
    doCallRealMethod().when(moveService).move(anyString(), anyString(), anyString(), anyString());

    mockMvc
        .perform(patch("/api/folders").param("folderPath", "source").param("newPath", "target"))
        .andExpect(status().isConflict())
        .andExpect(content().string("Destination already exists: target"));

    org.junit.jupiter.api.Assertions.assertEquals(
        "source bytes", Files.readString(source.resolve("data.txt")));
    org.junit.jupiter.api.Assertions.assertEquals(
        "destination bytes", Files.readString(target.resolve("data.txt")));
    verify(folderService, never()).getFolderTree(anyString(), anyBoolean());
  }

  @Test
  void renameOrMoveFolder_validRequest_returnsUpdatedTree() throws Exception {
    when(folderService.getFolderTree(tempDir.toString(), false)).thenReturn(rootFolder);

    mockMvc
        .perform(patch("/api/folders").param("folderPath", "oldName").param("newPath", "newName"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("root"));

    verify(moveService).move(tempDir.toString(), "user-1", "oldName", "newName");
    verify(folderService).getFolderTree(tempDir.toString(), false);
  }

  @Test
  void renameOrMoveFolder_includeChildCountsTrue_passesFlagToTreeResponse() throws Exception {
    when(folderService.getFolderTree(tempDir.toString(), true)).thenReturn(rootFolder);

    mockMvc
        .perform(
            patch("/api/folders")
                .param("folderPath", "oldName")
                .param("newPath", "newName")
                .param("includeChildCounts", "true"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("root"));

    verify(moveService).move(tempDir.toString(), "user-1", "oldName", "newName");
    verify(folderService).getFolderTree(tempDir.toString(), true);
  }

  @Test
  void renameOrMoveFolder_pathTraversal_returns400() throws Exception {
    doThrow(new InvalidPathException("Forbidden"))
        .when(moveService)
        .move(eq(tempDir.toString()), eq("user-1"), eq("safe"), eq("../../evil"));

    mockMvc
        .perform(patch("/api/folders").param("folderPath", "safe").param("newPath", "../../evil"))
        .andExpect(status().isBadRequest());
  }

  // ── GET /api/folders/content ───────────────────────────────────────────────

  @Test
  void getFolderContent_explicitDuplicateBadgesEnablesTheOptionalScan() throws Exception {
    FolderContentItemDto file =
        new FolderContentItemDto("a.txt", "a.txt", false, 4L, "text/plain", FIXED_TIME);
    file.setDuplicate(true);
    when(folderService.getFolderContentPage(
            eq(tempDir.toString()), eq(""), eq(0), eq(10), eq(null), eq(true), eq(true)))
        .thenReturn(new PageResponseDto<>(List.of(file), 1L, 1, 0));
    mockMvc
        .perform(
            get("/api/folders/content")
                .param("page", "0")
                .param("size", "10")
                .param("includeDuplicates", "true"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content[0].duplicate").value(true));
    verify(folderService)
        .getFolderContentPage(
            eq(tempDir.toString()), eq(""), eq(0), eq(10), eq(null), eq(true), eq(true));
  }

  @Test
  void getFolderContent_validRequest_returnsPageResponse() throws Exception {
    List<FolderContentItemDto> content =
        Arrays.asList(
            new FolderContentItemDto(
                "file1.txt", "file1.txt", false, 100L, "text/plain", FIXED_TIME),
            new FolderContentItemDto(
                "file2.txt", "file2.txt", false, 200L, "text/plain", FIXED_TIME));
    PageResponseDto<FolderContentItemDto> pageResponse = new PageResponseDto<>(content, 2L, 1, 0);

    when(folderService.getFolderContentPage(
            eq(tempDir.toString()), eq(""), eq(0), eq(10), eq(null), eq(true)))
        .thenReturn(pageResponse);

    mockMvc
        .perform(get("/api/folders/content").param("page", "0").param("size", "10"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content").isArray())
        .andExpect(jsonPath("$.content.length()").value(2))
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.totalPages").value(1))
        .andExpect(jsonPath("$.pageNumber").value(0))
        .andExpect(jsonPath("$.content[0].name").value("file1.txt"))
        .andExpect(jsonPath("$.content[1].name").value("file2.txt"))
        .andExpect(jsonPath("$.content[0].lastModifiedAt").value(FIXED_TIME))
        .andExpect(jsonPath("$.content[1].lastModifiedAt").value(FIXED_TIME));

    verify(folderService)
        .getFolderContentPage(eq(tempDir.toString()), eq(""), eq(0), eq(10), eq(null), eq(true));
  }

  @Test
  void getFolderContent_withPath_returnsPageResponse() throws Exception {
    List<FolderContentItemDto> content =
        Collections.singletonList(
            new FolderContentItemDto(
                "subfile.txt", "docs/subfile.txt", false, 50L, "text/plain", FIXED_TIME));
    PageResponseDto<FolderContentItemDto> pageResponse = new PageResponseDto<>(content, 1L, 1, 0);

    when(folderService.getFolderContentPage(
            eq(tempDir.toString()), eq("docs"), eq(0), eq(10), eq(null), eq(true)))
        .thenReturn(pageResponse);

    mockMvc
        .perform(
            get("/api/folders/content")
                .param("path", "docs")
                .param("page", "0")
                .param("size", "10"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content.length()").value(1))
        .andExpect(jsonPath("$.content[0].name").value("subfile.txt"))
        .andExpect(jsonPath("$.content[0].lastModifiedAt").value(FIXED_TIME));

    verify(folderService)
        .getFolderContentPage(
            eq(tempDir.toString()), eq("docs"), eq(0), eq(10), eq(null), eq(true));
  }

  @Test
  void getFolderContent_withSort_returnsSortedPageResponse() throws Exception {
    List<FolderContentItemDto> content =
        Arrays.asList(
            new FolderContentItemDto(
                "apple.txt", "apple.txt", false, 100L, "text/plain", FIXED_TIME),
            new FolderContentItemDto(
                "zebra.txt", "zebra.txt", false, 200L, "text/plain", FIXED_TIME));
    PageResponseDto<FolderContentItemDto> pageResponse = new PageResponseDto<>(content, 2L, 1, 0);

    when(folderService.getFolderContentPage(
            eq(tempDir.toString()), eq(""), eq(0), eq(10), eq("name,asc"), eq(true)))
        .thenReturn(pageResponse);

    mockMvc
        .perform(
            get("/api/folders/content")
                .param("page", "0")
                .param("size", "10")
                .param("sort", "name,asc"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content[0].name").value("apple.txt"))
        .andExpect(jsonPath("$.content[1].name").value("zebra.txt"))
        .andExpect(jsonPath("$.content[0].lastModifiedAt").value(FIXED_TIME))
        .andExpect(jsonPath("$.content[1].lastModifiedAt").value(FIXED_TIME));

    verify(folderService)
        .getFolderContentPage(
            eq(tempDir.toString()), eq(""), eq(0), eq(10), eq("name,asc"), eq(true));
  }

  @Test
  void getFolderContent_negativePage_returns400() throws Exception {
    mockMvc
        .perform(get("/api/folders/content").param("page", "-1").param("size", "10"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getFolderContent_zeroSize_returns400() throws Exception {
    mockMvc
        .perform(get("/api/folders/content").param("page", "0").param("size", "0"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getFolderContent_negativeSize_returns400() throws Exception {
    mockMvc
        .perform(get("/api/folders/content").param("page", "0").param("size", "-5"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getFolderContent_missingPageParam_returns400() throws Exception {
    mockMvc
        .perform(get("/api/folders/content").param("size", "10"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getFolderContent_missingSizeParam_returns400() throws Exception {
    mockMvc
        .perform(get("/api/folders/content").param("page", "0"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getFolderContent_invalidPath_returns400() throws Exception {
    when(folderService.getFolderContentPage(
            eq(tempDir.toString()), eq("../../evil"), eq(0), eq(10), eq(null), eq(true)))
        .thenThrow(new InvalidPathException("Path traversal attempt detected"));

    mockMvc
        .perform(
            get("/api/folders/content")
                .param("path", "../../evil")
                .param("page", "0")
                .param("size", "10"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getFolderContent_excludeDirectorySizes_passesFlagToService() throws Exception {
    PageResponseDto<FolderContentItemDto> emptyPage =
        new PageResponseDto<>(Collections.emptyList(), 0L, 0, 0);

    when(folderService.getFolderContentPage(
            eq(tempDir.toString()), eq(""), eq(0), eq(10), eq(null), eq(false)))
        .thenReturn(emptyPage);

    mockMvc
        .perform(
            get("/api/folders/content")
                .param("page", "0")
                .param("size", "10")
                .param("includeDirectorySizes", "false"))
        .andExpect(status().isOk());

    verify(folderService)
        .getFolderContentPage(eq(tempDir.toString()), eq(""), eq(0), eq(10), eq(null), eq(false));
  }

  @Test
  void getFolderSize_validPath_returnsSize() throws Exception {
    when(folderService.getDirectorySize(eq(tempDir.toString()), eq("docs"))).thenReturn(4096L);

    mockMvc
        .perform(get("/api/folders/size").param("path", "docs"))
        .andExpect(status().isOk())
        .andExpect(content().string("4096"));
  }

  @Test
  void getFolderContent_emptyFolder_returnsEmptyPage() throws Exception {
    PageResponseDto<FolderContentItemDto> emptyPage =
        new PageResponseDto<>(Collections.emptyList(), 0L, 0, 0);

    when(folderService.getFolderContentPage(
            eq(tempDir.toString()), eq(""), eq(0), eq(10), eq(null), eq(true)))
        .thenReturn(emptyPage);

    mockMvc
        .perform(get("/api/folders/content").param("page", "0").param("size", "10"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content").isArray())
        .andExpect(jsonPath("$.content.length()").value(0))
        .andExpect(jsonPath("$.totalElements").value(0))
        .andExpect(jsonPath("$.totalPages").value(0));
  }

  @Test
  void getFolderContent_secondPage_returnsCorrectPage() throws Exception {
    List<FolderContentItemDto> content =
        Collections.singletonList(
            new FolderContentItemDto(
                "file3.txt", "file3.txt", false, 300L, "text/plain", FIXED_TIME));
    PageResponseDto<FolderContentItemDto> pageResponse = new PageResponseDto<>(content, 3L, 2, 1);

    when(folderService.getFolderContentPage(
            eq(tempDir.toString()), eq(""), eq(1), eq(2), eq(null), eq(true)))
        .thenReturn(pageResponse);

    mockMvc
        .perform(get("/api/folders/content").param("page", "1").param("size", "2"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content.length()").value(1))
        .andExpect(jsonPath("$.totalElements").value(3))
        .andExpect(jsonPath("$.totalPages").value(2))
        .andExpect(jsonPath("$.pageNumber").value(1));
  }

  // ── GET /api/folders/search ──────────────────────────────────────────────

  @Test
  void searchInFolder_validRequest_returnsResults() throws Exception {
    List<SearchResult> results =
        Collections.singletonList(
            new SearchResult(
                "report.pdf", "docs/report.pdf", "file", 100L, "application/pdf", FIXED_TIME, 95));
    when(folderService.searchInFolder(
            eq(tempDir.toString()), eq("/"), eq("report"), eq(20), eq(60), any(SearchFilter.class)))
        .thenReturn(results);

    mockMvc
        .perform(get("/api/folders/search").param("folderPath", "/").param("query", "report"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].name").value("report.pdf"))
        .andExpect(jsonPath("$[0].path").value("docs/report.pdf"))
        .andExpect(jsonPath("$[0].type").value("file"))
        .andExpect(jsonPath("$[0].score").value(95));
  }

  @Test
  void searchInFolder_maxResultsAboveCap_isClampedToCap() throws Exception {
    when(folderService.searchInFolder(any(), any(), any(), anyInt(), anyInt(), any()))
        .thenReturn(Collections.emptyList());

    mockMvc
        .perform(
            get("/api/folders/search")
                .param("folderPath", "/")
                .param("query", "abc")
                .param("maxResults", "100000"))
        .andExpect(status().isOk());

    verify(folderService)
        .searchInFolder(
            eq(tempDir.toString()), eq("/"), eq("abc"), eq(100), eq(60), any(SearchFilter.class));
  }

  @Test
  void searchInFolder_maxResultsBelowCap_passesThrough() throws Exception {
    when(folderService.searchInFolder(any(), any(), any(), anyInt(), anyInt(), any()))
        .thenReturn(Collections.emptyList());

    mockMvc
        .perform(
            get("/api/folders/search")
                .param("folderPath", "/")
                .param("query", "abc")
                .param("maxResults", "5"))
        .andExpect(status().isOk());

    verify(folderService)
        .searchInFolder(
            eq(tempDir.toString()), eq("/"), eq("abc"), eq(5), eq(60), any(SearchFilter.class));
  }

  @Test
  void searchInFolder_negativeMaxResults_returns400() throws Exception {
    mockMvc
        .perform(
            get("/api/folders/search")
                .param("folderPath", "/")
                .param("query", "abc")
                .param("maxResults", "-1"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(folderService);
  }

  @Test
  void searchInFolder_blankQuery_returns400() throws Exception {
    mockMvc
        .perform(get("/api/folders/search").param("folderPath", "/").param("query", "   "))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(folderService);
  }

  @Test
  void searchInFolder_minScoreOutOfRange_isClamped() throws Exception {
    when(folderService.searchInFolder(any(), any(), any(), anyInt(), anyInt(), any()))
        .thenReturn(Collections.emptyList());

    mockMvc
        .perform(
            get("/api/folders/search")
                .param("folderPath", "/")
                .param("query", "abc")
                .param("minScore", "500"))
        .andExpect(status().isOk());
    verify(folderService)
        .searchInFolder(
            eq(tempDir.toString()), eq("/"), eq("abc"), eq(20), eq(100), any(SearchFilter.class));

    mockMvc
        .perform(
            get("/api/folders/search")
                .param("folderPath", "/")
                .param("query", "abc")
                .param("minScore", "-5"))
        .andExpect(status().isOk());
    verify(folderService)
        .searchInFolder(
            eq(tempDir.toString()), eq("/"), eq("abc"), eq(20), eq(0), any(SearchFilter.class));
  }

  @Test
  void searchInFolder_invalidFolderPath_returns400() throws Exception {
    when(folderService.searchInFolder(
            eq(tempDir.toString()),
            eq("../../evil"),
            eq("abc"),
            eq(20),
            eq(60),
            any(SearchFilter.class)))
        .thenThrow(new InvalidPathException("Path traversal attempt detected"));

    mockMvc
        .perform(get("/api/folders/search").param("folderPath", "../../evil").param("query", "abc"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void searchInFolder_missingQuery_returns400() throws Exception {
    mockMvc
        .perform(get("/api/folders/search").param("folderPath", "/"))
        .andExpect(status().isBadRequest());
  }
}
