package cloudpage.dto;

import cloudpage.model.SecureSendEvent.Action;
import java.time.Instant;

public record SecureSendEventDto(Action action, String fileName, Instant occurredAt) {}
