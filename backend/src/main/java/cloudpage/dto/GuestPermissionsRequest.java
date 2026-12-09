package cloudpage.dto;

import cloudpage.model.GuestPermission;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.Set;

public record GuestPermissionsRequest(@NotEmpty @Size(max = 7) Set<GuestPermission> permissions) {}
