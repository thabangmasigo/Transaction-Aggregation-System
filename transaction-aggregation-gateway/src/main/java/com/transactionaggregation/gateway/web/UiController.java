package com.transactionaggregation.gateway.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * The UI's pages are routes of one page app (static/index.html, built from ui/): opening
 * or reloading any of them serves that page, which shows the right one.
 */
@Controller
class UiController {

	@GetMapping({ "/", "/files", "/files/{fileId}", "/upload" })
	String index() {
		return "forward:/index.html";
	}

}
