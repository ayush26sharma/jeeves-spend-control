package dev.spendcontrol.alert;

import java.util.List;

import dev.spendcontrol.alert.AlertOutbox.AlertView;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AlertController {

	private final AlertOutbox alerts;

	public AlertController(AlertOutbox alerts) {
		this.alerts = alerts;
	}

	@GetMapping("/alerts")
	public List<AlertView> list() {
		return alerts.list();
	}

}
