package com.transactionaggregation.configserver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Serves config-repo/ from a git repository, as on AWS (here a local one). */
@SpringBootTest(properties = "management.server.port=")
@AutoConfigureMockMvc
class ConfigServerTests {

	private static final Path REPOSITORY = repository();

	@Autowired
	private MockMvc mvc;

	@DynamicPropertySource
	static void gitRepository(final DynamicPropertyRegistry registry) {
		registry.add("spring.cloud.config.server.git.uri", () -> REPOSITORY.toUri().toString());
	}

	@Test
	void servesAServicesFileAndTheSharedOneForItsProfile() throws Exception {
		// The service's own file first (it wins), then the shared one.
		this.mvc.perform(get("/transaction-aggregation-api/aws"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.propertySources", hasSize(2)))
			.andExpect(jsonPath("$.propertySources[0].name")
				.value(org.hamcrest.Matchers.endsWith("config-repo/transaction-aggregation-api-aws.yml")))
			.andExpect(jsonPath("$.propertySources[0].source['transaction-aggregation.aggregation.max-page-size']")
				.value(500))
			.andExpect(jsonPath("$.propertySources[1].source['spring.datasource.username']").value("transactions"));
	}

	@Test
	void servesNothingForAProfileWithoutFiles() throws Exception {
		this.mvc.perform(get("/transaction-aggregation-api/other"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.propertySources", hasSize(0)));
	}

	private static Path repository() {
		try {
			// Its real path: the config server refuses paths through symbolic links
			// (macOS /var).
			Path directory = Files.createTempDirectory("config-repository").toRealPath();
			Path configRepo = Files.createDirectories(directory.resolve("config-repo"));
			Files.writeString(configRepo.resolve("application-aws.yml"), "spring.datasource.username: transactions\n");
			Files.writeString(configRepo.resolve("transaction-aggregation-api-aws.yml"),
					"transaction-aggregation.aggregation.max-page-size: 500\n");
			try (Git git = Git.init().setDirectory(directory.toFile()).setInitialBranch("main").call()) {
				git.add().addFilepattern(".").call();
				git.commit().setMessage("config").setAuthor("test", "test@example.com").setSign(false).call();
			}
			return directory;
		}
		catch (IOException | GitAPIException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
