package dev.spendcontrol.alert;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Where alerts are posted, how often the sender looks for due ones, and the longest wait between retries. */
@ConfigurationProperties("spend.alerts")
public record AlertProperties(URI webhookUrl, Duration pollInterval, Duration backoffCap) {
}
