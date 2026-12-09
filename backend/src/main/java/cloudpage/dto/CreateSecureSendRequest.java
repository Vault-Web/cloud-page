package cloudpage.dto;

import cloudpage.model.GuestPermission;
import cloudpage.model.SecureSendMode;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Set;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CreateSecureSendRequest {

  @NotBlank private String filePath;

  @Future private Instant expiresAt;

  private SecureSendMode mode;

  @Size(max = 7)
  private Set<GuestPermission> permissions;

  @Size(max = 256)
  private String password;
}
