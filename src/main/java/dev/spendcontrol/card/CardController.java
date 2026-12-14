package dev.spendcontrol.card;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class CardController {

	private final CardRepository cards;

	public CardController(CardRepository cards) {
		this.cards = cards;
	}

	@PostMapping("/cards/{id}/unfreeze")
	public Card unfreeze(@PathVariable long id) {
		return cards.unfreeze(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such card"));
	}

}
