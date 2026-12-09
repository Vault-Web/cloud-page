package cloudpage.model;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;

public enum GuestPermission {
  VIEW(1),
  DOWNLOAD(2),
  UPLOAD(4),
  CREATE_FOLDER(8),
  RENAME(16),
  REPLACE(32),
  DELETE(64);

  private final int bit;

  GuestPermission(int bit) {
    this.bit = bit;
  }

  public static int encode(Collection<GuestPermission> permissions) {
    if (permissions.stream().anyMatch(java.util.Objects::isNull)) {
      throw new IllegalArgumentException("Invalid guest permission");
    }
    return permissions.stream().mapToInt(permission -> permission.bit).reduce(0, (a, b) -> a | b);
  }

  public static List<GuestPermission> decode(int mask) {
    return Arrays.stream(values()).filter(permission -> (mask & permission.bit) != 0).toList();
  }

  public boolean writes() {
    return this != VIEW && this != DOWNLOAD;
  }
}
