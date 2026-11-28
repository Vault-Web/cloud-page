package cloudpage.exceptions;

public class StorageQuotaExceededException extends IllegalArgumentException {
  public static final String HEADER_NAME = "X-Cloud-Error-Code";
  public static final String ERROR_CODE = "STORAGE_QUOTA_EXCEEDED";

  public StorageQuotaExceededException(String message) {
    super(message);
  }
}
