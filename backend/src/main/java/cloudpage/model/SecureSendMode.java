package cloudpage.model;

/** Permissions for an external link. Legacy links use READ_ONLY. */
public enum SecureSendMode {
  READ_ONLY(true, true, false),
  VIEW_ONLY(true, false, false),
  CONTRIBUTE(true, true, true),
  VIEW_AND_UPLOAD(true, false, true),
  UPLOAD_ONLY(false, false, true);

  public final boolean view;
  public final boolean download;
  public final boolean upload;

  SecureSendMode(boolean view, boolean download, boolean upload) {
    this.view = view;
    this.download = download;
    this.upload = upload;
  }
}
