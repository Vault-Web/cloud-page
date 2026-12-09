package cloudpage.config;

import cloudpage.model.SecureSendEvent.Action;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
class SecureSendActivitySchema {
  @Bean
  @DependsOn("entityManagerFactory")
  ApplicationRunner upgradeSecureSendActivity(JdbcTemplate jdbc, TransactionTemplate transaction) {
    return args -> {
      boolean postgres =
          Boolean.TRUE.equals(
              jdbc.execute(
                  (ConnectionCallback<Boolean>)
                      connection ->
                          "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())));
      if (!postgres) return;

      transaction.executeWithoutResult(
          status -> {
            var definitions =
                jdbc.queryForList(
                    """
                    SELECT pg_get_constraintdef(oid)
                    FROM pg_constraint
                    WHERE conrelid = to_regclass('secure_send_event')
                      AND conname = 'secure_send_event_action_check'
                    """,
                    String.class);
            // Hibernate creates the check for new databases, but ddl-auto=update doesn't
            // expand an existing enum check when new activity types are introduced.
            if (definitions.isEmpty()
                || Arrays.stream(Action.values())
                    .allMatch(
                        action -> definitions.getFirst().contains("'" + action.name() + "'"))) {
              return;
            }
            String actions =
                Arrays.stream(Action.values())
                    .map(action -> "'" + action.name() + "'")
                    .collect(Collectors.joining(", "));
            jdbc.execute(
                """
                ALTER TABLE secure_send_event
                  DROP CONSTRAINT secure_send_event_action_check,
                  ADD CONSTRAINT secure_send_event_action_check CHECK (action IN (%s))
                """
                    .formatted(actions));
          });
    };
  }
}
