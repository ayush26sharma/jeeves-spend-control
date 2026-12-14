package dev.spendcontrol.budget;

import dev.spendcontrol.budget.TeamRepository.TeamView;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class TeamController {

	private final TeamRepository teams;

	public TeamController(TeamRepository teams) {
		this.teams = teams;
	}

	@GetMapping("/teams/{id}")
	public TeamView get(@PathVariable long id) {
		return teams.view(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
	}

}
