package cloudpage.service;

import cloudpage.dto.CreatedSecureSend;
import cloudpage.dto.FolderContentItemDto;
import cloudpage.dto.PublicSecureSendDto;
import cloudpage.dto.SecureSendDto;
import cloudpage.dto.SecureSendEventDto;
import cloudpage.dto.SecureSendResource;
import cloudpage.dto.SharedFolderResource;
import cloudpage.exceptions.InvalidSecureSendPasswordException;
import cloudpage.exceptions.ResourceNotFoundException;
import cloudpage.exceptions.SecureSendUnavailableException;
import cloudpage.exceptions.ShareAccessDeniedException;
import cloudpage.exceptions.StorageQuotaExceededException;
import cloudpage.model.GuestPermission;
import cloudpage.model.SecureSend;
import cloudpage.model.SecureSendEvent;
import cloudpage.model.SecureSendEvent.Action;
import cloudpage.model.SecureSendMode;
import cloudpage.model.SharedResourceType;
import cloudpage.model.User;
import cloudpage.repository.SecureSendEventRepository;
import cloudpage.repository.SecureSendRepository;
import cloudpage.repository.UserRepository;
import cloudpage.util.FileUtils;
import cloudpage.util.StorageQuotaLock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

/** Creates, lists, revokes, reactivates, and resolves external links to files and folders. */
@Service
public class SecureSendService {

  private static final SecureRandom TOKEN_RANDOM = new SecureRandom();
  private static final int TOKEN_BYTES = 32;
  private static final Set<String> PREVIEW_TYPES =
      Set.of(
          "application/pdf",
          "image/jpeg",
          "image/png",
          "image/gif",
          "image/bmp",
          "image/webp",
          "image/avif",
          "text/plain",
          "text/markdown");
  private static final Map<String, String> EXTENSION_MEDIA_TYPES =
      Map.of(
          "pdf", "application/pdf",
          "jpg", "image/jpeg",
          "jpeg", "image/jpeg",
          "png", "image/png",
          "gif", "image/gif",
          "bmp", "image/bmp",
          "webp", "image/webp",
          "avif", "image/avif",
          "txt", "text/plain",
          "md", "text/markdown");
  private static final long GUEST_UPLOAD_LIMIT = 25L * 1024 * 1024;
  private static final Duration ACTIVITY_RETENTION = Duration.ofDays(30);

  private final SecureSendRepository secureSendRepository;
  private final UserRepository userRepository;
  private final FolderService folderService;
  private final FileService fileService;
  private final ResourceMoveService moveService;
  private final TrashService trashService;
  private final PasswordEncoder passwordEncoder;
  private final Clock clock;
  private final SecureSendEventRepository eventRepository;

  @Value("${cloudpage.secure-send.max-expiry:30d}")
  private Duration maxExpiry;

  @Value("${cloudpage.secure-send.retention:30d}")
  private Duration retention;

  @Value("${cloudpage.secure-send.max-upload-size:1GB}")
  private DataSize maxUploadSize = DataSize.ofGigabytes(1);

  @Autowired
  public SecureSendService(
      SecureSendRepository secureSendRepository,
      UserRepository userRepository,
      FolderService folderService,
      FileService fileService,
      PasswordEncoder passwordEncoder,
      SecureSendEventRepository eventRepository,
      ResourceMoveService moveService,
      TrashService trashService) {
    this(
        secureSendRepository,
        userRepository,
        folderService,
        fileService,
        passwordEncoder,
        Clock.systemUTC(),
        eventRepository,
        moveService,
        trashService);
  }

  SecureSendService(
      SecureSendRepository secureSendRepository,
      UserRepository userRepository,
      FolderService folderService,
      FileService fileService,
      PasswordEncoder passwordEncoder,
      Clock clock,
      SecureSendEventRepository eventRepository,
      ResourceMoveService moveService,
      TrashService trashService) {
    this.secureSendRepository = secureSendRepository;
    this.userRepository = userRepository;
    this.folderService = folderService;
    this.fileService = fileService;
    this.moveService = moveService;
    this.passwordEncoder = passwordEncoder;
    this.clock = clock;
    this.eventRepository = eventRepository;
    this.trashService = trashService;
    this.maxExpiry = Duration.ofDays(30);
    this.retention = Duration.ofDays(30);
  }

  /**
   * Creates a link to a file or a folder. A folder link grants the recipient the whole subtree
   * below it — browsing, single downloads and a ZIP of the lot — so the path is pinned to its
   * canonical location here and every later request is confined to it.
   */
  public CreatedSecureSend create(
      User owner, String relativeFilePath, Instant expiresAt, String password) throws IOException {
    return create(owner, relativeFilePath, expiresAt, password, null);
  }

  public CreatedSecureSend create(
      User owner, String relativeFilePath, Instant expiresAt, String password, SecureSendMode mode)
      throws IOException {
    return create(owner, relativeFilePath, expiresAt, password, mode, null);
  }

  public CreatedSecureSend create(
      User owner,
      String relativeFilePath,
      Instant expiresAt,
      String password,
      SecureSendMode mode,
      Collection<GuestPermission> permissions)
      throws IOException {
    Instant now = clock.instant();
    if (expiresAt != null && (!expiresAt.isAfter(now) || expiresAt.isAfter(now.plus(maxExpiry)))) {
      throw new IllegalArgumentException(
          "Expiry must be in the future and no more than " + maxExpiry.toDays() + " days away");
    }

    parseChildPath(relativeFilePath);
    return StorageQuotaLock.withLockResult(
        Path.of(owner.getRootFolderPath()),
        () -> createLocked(owner, relativeFilePath, expiresAt, password, mode, permissions, now));
  }

  private CreatedSecureSend createLocked(
      User owner,
      String relativeFilePath,
      Instant expiresAt,
      String password,
      SecureSendMode mode,
      Collection<GuestPermission> permissions,
      Instant now)
      throws IOException {
    Path targetReal = FileUtils.resolveActivePath(owner.getRootFolderPath(), relativeFilePath);
    if (!Files.isReadable(targetReal)
        || !(Files.isRegularFile(targetReal) || Files.isDirectory(targetReal))) {
      throw new ResourceNotFoundException("Resource", "Path", relativeFilePath);
    }

    // Resolve and store the canonical target so the original symlink cannot later redirect the
    // link, while retaining a portable path relative to the owner's root.
    Path rootReal = Paths.get(owner.getRootFolderPath()).toRealPath().normalize();
    if (targetReal.equals(rootReal)) {
      throw new IllegalArgumentException("The storage root itself cannot be shared as a link");
    }

    if (mode != null && mode != SecureSendMode.READ_ONLY && !Files.isDirectory(targetReal)) {
      throw new IllegalArgumentException("Choose a folder for custom guest permissions");
    }
    if (permissions == null && mode != null && mode.upload && expiresAt == null) {
      throw new IllegalArgumentException("Guest uploads require an expiration date");
    }
    String token = generateToken();
    SecureSend send = new SecureSend();
    send.setId(UUID.randomUUID().toString());
    send.setOwnerId(owner.getId());
    send.setTokenHash(hashToken(token));
    send.setRelativeFilePath(rootReal.relativize(targetReal).toString());
    String identity = resourceIdentity(targetReal);
    if (identity == null) {
      throw new IllegalArgumentException("Cannot identify this file or folder for Secure Send");
    }
    send.setResourceIdentity(identity);
    send.setDisplayName(targetReal.getFileName().toString());
    send.setResourceType(
        Files.isDirectory(targetReal) ? SharedResourceType.FOLDER : SharedResourceType.FILE);
    send.setMode(mode);
    send.setCreatedAt(now);
    send.setExpiresAt(expiresAt);
    if (permissions != null) {
      applyPermissions(send, permissions);
    }
    if (StringUtils.hasText(password)) {
      send.setPasswordHash(passwordEncoder.encode(password));
    }

    return new CreatedSecureSend(secureSendRepository.save(send), token);
  }

  public List<SecureSendDto> list(String ownerId) {
    return secureSendRepository.findByOwnerIdOrderByCreatedAtDesc(ownerId).stream()
        .map(send -> toDto(send, null))
        .toList();
  }

  @Transactional
  public void revoke(String ownerId, String id) {
    SecureSend send =
        secureSendRepository
            .lockByIdAndOwnerId(id, ownerId)
            .orElseThrow(() -> new ResourceNotFoundException("SecureSend", "id", id));
    if (send.getRevokedAt() == null) {
      send.setRevokedAt(clock.instant());
      secureSendRepository.save(send);
    }
  }

  /** Restores an unexpired owner's link without changing its token or other settings. */
  @Transactional
  public void reactivate(String ownerId, String id) {
    SecureSend send =
        secureSendRepository
            .lockByIdAndOwnerId(id, ownerId)
            .orElseThrow(() -> new ResourceNotFoundException("SecureSend", "id", id));
    if (send.getRevokedAt() == null) {
      throw new IllegalArgumentException("Link is not revoked");
    }
    if (send.getExpiresAt() != null && !send.getExpiresAt().isAfter(clock.instant())) {
      throw new IllegalArgumentException("Expired links cannot be reactivated");
    }
    resolveWithin(send, "");
    send.setRevokedAt(null);
    secureSendRepository.save(send);
  }

  @Transactional
  public void delete(String ownerId, String id) {
    SecureSend send =
        secureSendRepository
            .lockByIdAndOwnerId(id, ownerId)
            .orElseThrow(() -> new ResourceNotFoundException("SecureSend", "id", id));
    secureSendRepository.delete(send);
  }

  /**
   * Describes a link without checking the password, so the public landing page can name the shared
   * resource and state that a password is needed. Expired, revoked and unknown tokens are
   * indistinguishable from the outside.
   */
  public PublicSecureSendDto describe(String token) {
    SecureSend send = requireActive(token);
    ResolvedSend resolved = resolveWithin(send, "");
    boolean directory = Files.isDirectory(resolved.target());
    // A folder is described without a size: totalling it means walking the whole
    // subtree, and this page is reachable by anyone holding the link, before any
    // password has been entered.
    long size = 0L;
    if (!directory) {
      try {
        size = Files.size(resolved.target());
      } catch (IOException exception) {
        throw new SecureSendUnavailableException();
      }
    }
    return new PublicSecureSendDto(
        send.getDisplayName(),
        size,
        send.getExpiresAt(),
        send.getPasswordHash() != null,
        directory ? SharedResourceType.FOLDER : SharedResourceType.FILE,
        send.modeOrDefault(),
        send.permissions());
  }

  /** Resolves the shared file itself, or one file inside a shared folder. */
  public SecureSendResource resolve(String token, String password, String childPath) {
    return resolveFile(token, password, childPath, true);
  }

  public SecureSendResource preview(String token, String password, String childPath) {
    return resolveFile(token, password, childPath, false);
  }

  private SecureSendResource resolveFile(
      String token, String password, String childPath, boolean download) {
    SecureSend send = requireAccess(token, password);
    requirePermission(send.allows(download ? GuestPermission.DOWNLOAD : GuestPermission.VIEW));
    ResolvedSend resolved = resolveWithin(send, childPath);
    if (!Files.isRegularFile(resolved.target())) {
      throw new SecureSendUnavailableException();
    }
    try {
      if (!download && !send.allows(GuestPermission.DOWNLOAD)) {
        requirePermission(supportsInlinePreview(mediaTypeOf(resolved.target())));
      }
      SecureSendResource result =
          new SecureSendResource(resolved.target(), fileService.loadAsResource(resolved.target()));
      if (download)
        recordEvent(send, Action.DOWNLOADED, resolved.target().getFileName().toString());
      return result;
    } catch (ShareAccessDeniedException exception) {
      throw exception;
    } catch (IOException | RuntimeException exception) {
      throw new SecureSendUnavailableException();
    }
  }

  /**
   * The media type a shared file is served as. Slim container images often ship without a MIME
   * database, so the types a guest may preview fall back to their extension; anything else stays
   * unknown and is only ever offered as a download.
   */
  public static String mediaTypeOf(Path file) {
    String probed = null;
    try {
      probed = Files.probeContentType(file);
    } catch (IOException ignored) {
      // Fall through to the extension.
    }
    if (probed != null) {
      return probed;
    }
    String name = file.getFileName() == null ? "" : file.getFileName().toString();
    int dot = name.lastIndexOf('.');
    String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    return EXTENSION_MEDIA_TYPES.get(extension);
  }

  public static boolean supportsInlinePreview(String mediaType) {
    return mediaType != null && PREVIEW_TYPES.contains(mediaType);
  }

  /**
   * Lists one level of a shared folder so the recipient can navigate it. Symlinks and the trash are
   * left out, and every entry is checked to still sit inside the share before it is reported.
   */
  public List<FolderContentItemDto> listFolder(String token, String password, String childPath)
      throws IOException {
    SecureSend send = requireAccess(token, password);
    requirePermission(send.allows(GuestPermission.VIEW));
    ResolvedSend resolved = resolveWithin(send, childPath);
    if (!Files.isDirectory(resolved.target())) {
      throw new SecureSendUnavailableException();
    }
    try (var children = Files.list(resolved.target())) {
      return children
          .filter(path -> !Files.isSymbolicLink(path))
          .filter(path -> !FileUtils.TRASH_DIR.equals(path.getFileName().toString()))
          .map(path -> toContentItem(resolved, path, childPath))
          .sorted(
              Comparator.comparing(FolderContentItemDto::getName, String.CASE_INSENSITIVE_ORDER))
          .toList();
    }
  }

  private FolderContentItemDto toContentItem(ResolvedSend resolved, Path path, String childPath) {
    try {
      Path real = path.toRealPath().normalize();
      if (!real.startsWith(resolved.target()) || !real.startsWith(resolved.sharedRoot())) {
        throw new SecureSendUnavailableException();
      }
      BasicFileAttributes attributes =
          Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      boolean directory = attributes.isDirectory();
      String relative = resolved.target().relativize(real).toString().replace('\\', '/');
      String prefix = childPath == null || childPath.isBlank() ? "" : childPath + "/";
      return new FolderContentItemDto(
          path.getFileName().toString(),
          prefix + relative,
          directory,
          directory ? 0L : attributes.size(),
          directory ? null : Files.probeContentType(path),
          attributes.lastModifiedTime().toMillis());
    } catch (IOException exception) {
      throw new SecureSendUnavailableException();
    }
  }

  /** The folder to stream as a ZIP: the whole share, or one folder inside it. */
  public SharedFolderResource resolveFolderArchive(
      String token, String password, String childPath) {
    SecureSend send = requireAccess(token, password);
    requirePermission(send.allows(GuestPermission.DOWNLOAD));
    ResolvedSend resolved = resolveWithin(send, childPath);
    if (!Files.isDirectory(resolved.target())) {
      throw new SecureSendUnavailableException();
    }
    recordEvent(send, Action.DOWNLOADED, resolved.target().getFileName().toString() + ".zip");
    return new SharedFolderResource(resolved.ownerRoot(), resolved.target());
  }

  public void open(String token, String password) {
    SecureSend send = requireAccess(token, password);
    resolveWithin(send, "");
    recordEvent(send, Action.OPENED, null);
  }

  @Transactional
  public void updatePermissions(
      String ownerId, String id, Collection<GuestPermission> permissions) {
    SecureSend send =
        secureSendRepository
            .lockByIdAndOwnerId(id, ownerId)
            .orElseThrow(() -> new ResourceNotFoundException("SecureSend", "id", id));
    applyPermissions(send, permissions);
    secureSendRepository.save(send);
  }

  private void applyPermissions(SecureSend send, Collection<GuestPermission> permissions) {
    if (permissions.isEmpty() || send.resourceTypeOrFile() != SharedResourceType.FOLDER) {
      throw new IllegalArgumentException(
          "Select at least one guest permission for a shared folder");
    }
    int mask = GuestPermission.encode(permissions);
    if (!permissions.contains(GuestPermission.VIEW)
        && permissions.stream().anyMatch(permission -> permission != GuestPermission.UPLOAD)) {
      throw new IllegalArgumentException(
          "Browsing is required for actions on existing folder contents");
    }
    if (permissions.stream().anyMatch(GuestPermission::writes) && send.getExpiresAt() == null) {
      throw new IllegalArgumentException("Guest changes require an expiration date");
    }
    send.setPermissionMask(mask);
  }

  @Transactional
  public void upload(String token, String password, MultipartFile file) throws IOException {
    upload(token, password, "", file);
  }

  @Transactional
  public void upload(String token, String password, String folderPath, MultipartFile file)
      throws IOException {
    SecureSend send = requireWrite(token, password, GuestPermission.UPLOAD);
    validateGuestFile(file);
    String name = file.getOriginalFilename();
    validateSimpleName(name);
    if (!send.allows(GuestPermission.VIEW)) {
      requirePermission(folderPath == null || folderPath.isEmpty());
    }
    ResolvedSend resolved = resolveMutation(send, folderPath, true);
    requirePermission(Files.isDirectory(resolved.target()));
    writeWithinGuestQuota(
        send,
        file.getSize(),
        () ->
            fileService.uploadFileWithoutDuplicateHints(
                resolved.ownerRoot().toString(),
                relativePath(resolved, resolved.target()),
                file,
                resolved.ownerQuotaMb()));
    recordMutation(send, Action.UPLOADED, name);
  }

  @Transactional
  public void createGuestFolder(String token, String password, String parent, String name)
      throws IOException {
    SecureSend send = requireWrite(token, password, GuestPermission.CREATE_FOLDER);
    validateSimpleName(name);
    ResolvedSend resolved = resolveMutation(send, parent, true);
    requirePermission(Files.isDirectory(resolved.target()));
    folderService.createFolder(
        resolved.ownerRoot().toString(), relativePath(resolved, resolved.target()), name);
    recordMutation(send, Action.FOLDER_CREATED, name);
  }

  @Transactional(rollbackFor = IOException.class)
  public void renameGuestEntry(String token, String password, String path, String name)
      throws IOException {
    SecureSend send = requireWrite(token, password, GuestPermission.RENAME);
    validateSimpleName(name);
    ResolvedSend resolved = resolveMutation(send, path, false);
    String source = relativePath(resolved, resolved.target());
    String destination = relativePath(resolved, resolved.target().resolveSibling(name));
    moveService.move(resolved.ownerRoot().toString(), send.getOwnerId(), source, destination);
    recordMutation(send, Action.RENAMED, name);
  }

  @Transactional
  public void trashGuestEntry(String token, String password, String path) throws IOException {
    SecureSend send = requireWrite(token, password, GuestPermission.DELETE);
    ResolvedSend resolved = resolveMutation(send, path, false);
    String destination = relativePath(resolved, resolved.target());
    if (Files.isDirectory(resolved.target())) {
      trashService.moveFolderToTrash(
          resolved.ownerRoot().toString(), send.getOwnerId(), destination);
    } else {
      trashService.moveToTrash(resolved.ownerRoot().toString(), send.getOwnerId(), destination);
    }
    recordMutation(send, Action.DELETED, resolved.target().getFileName().toString());
  }

  public String guestFileRevision(String token, String password, String path) throws IOException {
    SecureSend send = requireAccess(token, password);
    requirePermission(send.allows(GuestPermission.REPLACE));
    ResolvedSend resolved = resolveMutation(send, path, false);
    requirePermission(Files.isRegularFile(resolved.target()));
    return fileService.loadAsResource(resolved.target()).getETag();
  }

  @Transactional
  public void replaceGuestFile(
      String token, String password, String path, String revision, MultipartFile file)
      throws IOException {
    SecureSend send = requireWrite(token, password, GuestPermission.REPLACE);
    if (file.getSize() > GUEST_UPLOAD_LIMIT) {
      throw new IllegalArgumentException("Choose a file of at most 25 MB");
    }
    if (revision == null || !revision.matches("\"[^\"\r\n]+\"")) {
      throw new IllegalArgumentException("A single file revision is required");
    }
    ResolvedSend resolved = resolveMutation(send, path, false);
    fileService.withStorageWriteLock(
        resolved.ownerRoot(),
        resolved.target(),
        () -> {
          ResolvedSend current = resolveMutation(send, path, false);
          requirePermission(
              current.target().equals(resolved.target()) && Files.isRegularFile(current.target()));
          fileService.checkIfMatch(current.target(), revision);
          long existingSize = Files.size(current.target());
          writeWithinGuestQuota(
              send,
              Math.max(0, file.getSize() - existingSize),
              () -> {
                fileService.validateReplacementWithinQuota(
                    current.ownerRoot().toString(),
                    existingSize,
                    file.getSize(),
                    current.ownerQuotaMb());
                try (var input = file.getInputStream()) {
                  FileUtils.replaceAtomically(current.target(), input);
                }
              });
        });
    recordMutation(send, Action.REPLACED, resolved.target().getFileName().toString());
  }

  private void writeWithinGuestQuota(SecureSend send, long addedBytes, FileService.EditAction write)
      throws IOException {
    long used = send.getGuestUploadedBytes() == null ? 0 : send.getGuestUploadedBytes();
    if (addedBytes > 0 && addedBytes > maxUploadSize.toBytes() - used) {
      throw new StorageQuotaExceededException("This file exceeds the upload limit for this link");
    }
    try {
      write.run();
    } catch (StorageQuotaExceededException ex) {
      throw new StorageQuotaExceededException("There is not enough space to save this file");
    }
    send.setGuestUploadedBytes(used + addedBytes);
  }

  private SecureSend requireWrite(String token, String password, GuestPermission permission) {
    SecureSend send =
        secureSendRepository
            .lockByTokenHash(hashToken(token))
            .orElseThrow(SecureSendUnavailableException::new);
    validateAccess(send, password);
    requirePermission(
        send.allows(permission) && send.resourceTypeOrFile() == SharedResourceType.FOLDER);
    return send;
  }

  private ResolvedSend resolveMutation(SecureSend send, String childPath, boolean allowRoot) {
    ResolvedSend resolved = resolveWithin(send, childPath);
    requirePermission(allowRoot || !resolved.sharedRoot().equals(resolved.target()));
    Path candidate = resolved.sharedRoot();
    for (Path part : parseChildPath(childPath)) {
      if (part.toString().isEmpty()) continue;
      requirePermission(!part.toString().equals(".") && !part.toString().equals(".."));
      candidate = candidate.resolve(part);
      requirePermission(!Files.isSymbolicLink(candidate));
    }
    return resolved;
  }

  private String relativePath(ResolvedSend resolved, Path target) {
    return resolved.ownerRoot().relativize(target).toString();
  }

  private void validateGuestFile(MultipartFile file) {
    if (file.isEmpty() || file.getSize() > GUEST_UPLOAD_LIMIT) {
      throw new IllegalArgumentException("Choose a non-empty file of at most 25 MB");
    }
  }

  private void validateSimpleName(String name) {
    if (name == null
        || name.isBlank()
        || name.equals(".")
        || name.equals("..")
        || name.indexOf('/') >= 0
        || name.indexOf('\\') >= 0
        || name.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("Choose a valid file or folder name");
    }
    FileUtils.rejectTrashPath(Path.of(name));
  }

  private void recordMutation(SecureSend send, Action action, String name) {
    recordEvent(send, action, name);
    secureSendRepository.recordAccess(send.getId(), clock.instant());
  }

  public List<SecureSendEventDto> activity(String ownerId, String id) {
    secureSendRepository
        .findByIdAndOwnerId(id, ownerId)
        .orElseThrow(() -> new ResourceNotFoundException("SecureSend", "id", id));
    return eventRepository
        .findTop40ByShareIdAndOccurredAtAfterOrderByOccurredAtDescIdDesc(
            id, clock.instant().minus(ACTIVITY_RETENTION))
        .stream()
        .map(
            event ->
                new SecureSendEventDto(
                    event.getAction(), event.getFileName(), event.getOccurredAt()))
        .toList();
  }

  private void recordEvent(SecureSend send, Action action, String fileName) {
    eventRepository.save(new SecureSendEvent(send, action, fileName, clock.instant()));
  }

  private void requirePermission(boolean allowed) {
    if (!allowed) throw new ShareAccessDeniedException("This action is not allowed for this link");
  }

  private SecureSend requireActive(String token) {
    SecureSend send =
        secureSendRepository
            .findByTokenHash(hashToken(token))
            .orElseThrow(SecureSendUnavailableException::new);
    validateActive(send);
    return send;
  }

  private void validateActive(SecureSend send) {
    boolean expired = send.getExpiresAt() != null && !send.getExpiresAt().isAfter(clock.instant());
    if (send.getRevokedAt() != null || expired || send.getResourceIdentity() == null) {
      throw new SecureSendUnavailableException();
    }
  }

  private SecureSend requireAccess(String token, String password) {
    SecureSend send = requireActive(token);
    validateAccess(send, password);
    secureSendRepository.recordAccess(send.getId(), clock.instant());
    return send;
  }

  private void validateAccess(SecureSend send, String password) {
    validateActive(send);
    if (send.getPasswordHash() != null
        && (!StringUtils.hasText(password)
            || !passwordEncoder.matches(password, send.getPasswordHash()))) {
      throw new InvalidSecureSendPasswordException();
    }
  }

  /**
   * Resolves a path inside a link and confines it to the shared resource. A file link accepts no
   * child path at all; a folder link accepts one that stays below the shared folder, checked again
   * after symlinks have been resolved. Anything else is reported as an unavailable link, so a
   * probing recipient learns nothing about the owner's storage.
   */
  private ResolvedSend resolveWithin(SecureSend send, String childPath) {
    User owner =
        userRepository.findById(send.getOwnerId()).orElseThrow(SecureSendUnavailableException::new);
    try {
      Path rootReal = Paths.get(owner.getRootFolderPath()).toRealPath().normalize();
      Path sharedRoot =
          FileUtils.resolveActivePath(rootReal.toString(), send.getRelativeFilePath());
      if (send.getResourceIdentity() == null
          || !send.getResourceIdentity().equals(resourceIdentity(sharedRoot))) {
        throw new SecureSendUnavailableException();
      }

      Path child = parseChildPath(childPath);
      rejectTrashPath(child);
      if (!child.toString().isEmpty() && !Files.isDirectory(sharedRoot)) {
        throw new SecureSendUnavailableException();
      }
      Path target = sharedRoot.resolve(child).normalize();
      if (!target.startsWith(sharedRoot) || !Files.exists(target)) {
        throw new SecureSendUnavailableException();
      }
      Path targetReal = target.toRealPath().normalize();
      if (!targetReal.startsWith(sharedRoot) || !targetReal.startsWith(rootReal)) {
        throw new SecureSendUnavailableException();
      }
      return new ResolvedSend(rootReal, sharedRoot, targetReal, owner.getStorageQuotaMb());
    } catch (IOException | RuntimeException exception) {
      throw new SecureSendUnavailableException();
    }
  }

  private String resourceIdentity(Path path) throws IOException {
    BasicFileAttributes attributes =
        Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attributes.fileKey() == null || !(attributes.isRegularFile() || attributes.isDirectory())) {
      return null;
    }
    return sha256(attributes.fileKey() + "\n" + attributes.creationTime());
  }

  private Path parseChildPath(String value) {
    try {
      Path path = value == null || value.isBlank() ? Path.of("") : Path.of(value);
      if (path.isAbsolute()) {
        throw new SecureSendUnavailableException();
      }
      return path;
    } catch (java.nio.file.InvalidPathException exception) {
      throw new SecureSendUnavailableException();
    }
  }

  private void rejectTrashPath(Path path) {
    for (Path part : path) {
      if (FileUtils.TRASH_DIR.equals(part.toString())) {
        throw new SecureSendUnavailableException();
      }
    }
  }

  /** The owner's root, the pinned shared resource, and the requested path inside it. */
  private record ResolvedSend(Path ownerRoot, Path sharedRoot, Path target, Long ownerQuotaMb) {}

  public SecureSendDto toDto(SecureSend send, String url) {
    return new SecureSendDto(
        send.getId(),
        url,
        send.getDisplayName(),
        send.resourceTypeOrFile(),
        send.getCreatedAt(),
        send.getExpiresAt(),
        send.getPasswordHash() != null,
        send.getRevokedAt() != null,
        send.getResourceIdentity() == null,
        send.getLastAccessedAt(),
        send.modeOrDefault(),
        send.permissions());
  }

  @Scheduled(cron = "${cloudpage.secure-send.cleanup-cron:0 30 3 * * *}")
  @Transactional
  public void deleteExpiredRecords() {
    eventRepository.purgeBefore(clock.instant().minus(ACTIVITY_RETENTION));
    secureSendRepository.deleteByExpiresAtBefore(clock.instant().minus(retention));
  }

  private String generateToken() {
    byte[] bytes = new byte[TOKEN_BYTES];
    TOKEN_RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private String hashToken(String token) {
    if (!StringUtils.hasText(token)) {
      throw new SecureSendUnavailableException();
    }
    return sha256(token);
  }

  private String sha256(String value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 algorithm not available", exception);
    }
  }
}
