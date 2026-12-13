package dev.spendcontrol.authorization;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/authorizations")
public class AuthorizationController {

	private final AuthorizationService service;

	private final AuthorizationRepository authorizations;

	public AuthorizationController(AuthorizationService service, AuthorizationRepository authorizations) {
		this.service = service;
		this.authorizations = authorizations;
	}

	@PostMapping
	public SwipeResponse authorize(@Valid @RequestBody SwipeRequest request) {
		return service.authorize(request);
	}

	@PostMapping("/{networkAuthId}/reverse")
	public StoredAuthorization reverse(@PathVariable String networkAuthId) {
		return service.reverse(networkAuthId);
	}

	@GetMapping("/{networkAuthId}")
	public StoredAuthorization get(@PathVariable String networkAuthId) {
		return authorizations.find(networkAuthId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
	}

}
