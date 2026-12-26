package cloudpage.exceptions;

import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;

@ControllerAdvice(basePackages = "cloudpage.controller")
public class GlobalExceptionHandler {

  @ExceptionHandler(FileNotFoundException.class)
  public ResponseEntity<String> handleFileNotFoundException(FileNotFoundException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.NOT_FOUND);
  }

  @ExceptionHandler(ResourceNotFoundException.class)
  public ResponseEntity<String> handleResourceNotFoundException(ResourceNotFoundException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.NOT_FOUND);
  }

  @ExceptionHandler(UnauthorizedAccessException.class)
  public ResponseEntity<String> handleUnauthorizedAccessException(UnauthorizedAccessException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.UNAUTHORIZED);
  }

  @ExceptionHandler(ShareAccessDeniedException.class)
  public ResponseEntity<String> handleShareAccessDeniedException(ShareAccessDeniedException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.FORBIDDEN);
  }

  @ExceptionHandler(InvalidPathException.class)
  public ResponseEntity<String> handleInvalidPathException(InvalidPathException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.BAD_REQUEST);
  }

  @ExceptionHandler(FileDeletionException.class)
  public ResponseEntity<String> handleFileDeletionException(FileDeletionException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.BAD_REQUEST);
  }

  @ExceptionHandler(FileAccessException.class)
  public ResponseEntity<String> handleFileAccessException(FileAccessException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.INTERNAL_SERVER_ERROR);
  }

  @ExceptionHandler(SecureSendUnavailableException.class)
  public ResponseEntity<String> handleSecureSendUnavailableException(
      SecureSendUnavailableException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.NOT_FOUND);
  }

  @ExceptionHandler(InvalidSecureSendPasswordException.class)
  public ResponseEntity<String> handleInvalidSecureSendPasswordException(
      InvalidSecureSendPasswordException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.UNAUTHORIZED);
  }

  @ExceptionHandler(ResourceConflictException.class)
  public ResponseEntity<String> handleResourceConflictException(ResourceConflictException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.PRECONDITION_FAILED);
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<String> handleIllegalArgumentException(IllegalArgumentException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.BAD_REQUEST);
  }

  @ExceptionHandler(StorageQuotaExceededException.class)
  public ResponseEntity<String> handleStorageQuotaExceededException(
      StorageQuotaExceededException ex) {
    return ResponseEntity.badRequest()
        .header(StorageQuotaExceededException.HEADER_NAME, StorageQuotaExceededException.ERROR_CODE)
        .body(ex.getMessage());
  }

  @ExceptionHandler(ResourceAlreadyExistsException.class)
  public ResponseEntity<String> handleResourceAlreadyExistsException(
      ResourceAlreadyExistsException ex) {
    return new ResponseEntity<>(ex.getMessage(), HttpStatus.CONFLICT);
  }

  @ExceptionHandler(PessimisticLockingFailureException.class)
  public ResponseEntity<String> handlePessimisticLockingFailure() {
    return new ResponseEntity<>(
        "This item is currently in use. Please try again shortly.", HttpStatus.CONFLICT);
  }
}
