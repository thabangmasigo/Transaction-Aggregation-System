package com.transactionaggregation.ingestion.file;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.transactionaggregation.ingestion.file.storage.FileStore;
import com.transactionaggregation.ingestion.file.storage.S3Location;
import com.transactionaggregation.ingestion.security.SecurityConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("local")
@WebMvcTest(FileController.class)
@Import(SecurityConfiguration.class)
class FileControllerTests {

	@Autowired
	private MockMvc mvc;

	@MockitoBean
	private FileTracking files;

	@MockitoBean
	private FileIntake intake;

	@MockitoBean
	private FileLifecycle lifecycle;

	@MockitoBean
	private FileStore store;

	@MockitoBean
	private FileProperties properties;

	@MockitoBean
	private JwtDecoder jwtDecoder;

	@BeforeEach
	void setUp() {
		given(this.properties.uploads()).willReturn(new FileProperties.Uploads("uploads", "incoming/"));
	}

	@Test
	void needsAnAccessToken() throws Exception {
		this.mvc.perform(get("/api/v1/files")).andExpect(status().isUnauthorized());
		then(this.files).shouldHaveNoInteractions();
	}

	@Test
	void listsTheUsersOwnFiles() throws Exception {
		given(this.files.list("alice", 0, 20)).willReturn(page(file("f1", "alice", 10L)));

		this.mvc.perform(get("/api/v1/files").with(user("alice")))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.files[0].fileId").value("f1"))
			.andExpect(jsonPath("$.files[0].state").value("QUEUED"))
			.andExpect(jsonPath("$.totalElements").value(1));
	}

	@Test
	void listsEveryonesFilesForAnAdmin() throws Exception {
		given(this.files.list(null, 1, 5)).willReturn(page(file("f1", "alice", null)));

		this.mvc.perform(get("/api/v1/files?page=1&size=5").with(admin("root")))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.files[0].submittedBy").value("alice"));
	}

	@Test
	void showsTheUsersOwnFileWithItsProgress() throws Exception {
		given(this.files.find("f1")).willReturn(Optional.of(file("f1", "alice", 10L)));

		this.mvc.perform(get("/api/v1/files/f1").with(user("alice")))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.fileName").value("october.csv"))
			.andExpect(jsonPath("$.badFileAvailable").value(false));
	}

	@Test
	void answersNotFoundForSomeoneElsesFile() throws Exception {
		given(this.files.find("f1")).willReturn(Optional.of(file("f1", "alice", null)));

		this.mvc.perform(get("/api/v1/files/f1").with(user("bob"))).andExpect(status().isNotFound());
		this.mvc.perform(post("/api/v1/files/f1/cancel").with(user("bob"))).andExpect(status().isNotFound());
		then(this.lifecycle).should(never()).requestCancel(anyString());
	}

	@Test
	void showsAnyFileToAnAdmin() throws Exception {
		given(this.files.find("f1")).willReturn(Optional.of(file("f1", "alice", null)));

		this.mvc.perform(get("/api/v1/files/f1").with(admin("root"))).andExpect(status().isOk());
	}

	@Test
	void storesAnUploadAndRecordsItForTheUser() throws Exception {
		given(this.intake.validate(any())).willReturn(List.of());
		given(this.intake.describe(anyString(), any(), anyString(), any(), any()))
			.willAnswer((invocation) -> received(invocation.getArgument(0), "alice"));
		given(this.files.find(anyString()))
			.willAnswer((invocation) -> Optional.of(file(invocation.getArgument(0), "alice", 2L)));

		this.mvc
			.perform(multipart("/api/v1/files").file(csv("../October 2026.csv"))
				.param("sourceSystem", "CORE_BANKING")
				.param("expectedRecordCount", "2")
				.with(user("alice")))
			.andExpect(status().isCreated())
			.andExpect(header().string("Location", org.hamcrest.Matchers.startsWith("/api/v1/files/")));

		ArgumentCaptor<S3Location> location = ArgumentCaptor.forClass(S3Location.class);
		then(this.store).should()
			.write(location.capture(), any(InputStream.class), anyLong(), eq("text/csv"), anyMap());
		assertThat(location.getValue().bucket()).isEqualTo("uploads");
		// Under its file id, with a safe name.
		assertThat(location.getValue().key()).matches("incoming/[0-9a-f-]{36}/October_2026\\.csv");
		ArgumentCaptor<FileEvent> event = ArgumentCaptor.forClass(FileEvent.class);
		then(this.intake).should().validate(event.capture());
		assertThat(event.getValue().submittedBy()).isEqualTo("alice");
		assertThat(event.getValue().sourceSystem()).isEqualTo("CORE_BANKING");
		assertThat(event.getValue().sizeBytes()).isEqualTo(csv("x.csv").getSize());
		then(this.intake).should().record(any());
	}

	@Test
	void rejectsAnUploadThatIsNeitherCsvNorJsonLines() throws Exception {
		this.mvc
			.perform(multipart("/api/v1/files")
				.file(new MockMultipartFile("file", "notes.txt", "text/plain", "hi".getBytes(StandardCharsets.UTF_8)))
				.with(user("alice")))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.errors[0]").value(org.hamcrest.Matchers.startsWith("file: ")));
		then(this.store).shouldHaveNoInteractions();
		then(this.intake).should(never()).record(any());
	}

	@Test
	void refusesToCancelAFileThatHasEnded() throws Exception {
		TrackedFile file = file("f1", "alice", null);
		file.finish(FileState.COMPLETED, 0L, null, null, Instant.now());
		given(this.files.find("f1")).willReturn(Optional.of(file));

		this.mvc.perform(post("/api/v1/files/f1/cancel").with(user("alice"))).andExpect(status().isConflict());
	}

	@Test
	void downloadsTheBadTransactionsFile() throws Exception {
		TrackedFile file = file("f1", "alice", null);
		file.finish(FileState.COMPLETED, 1L, "s3://files/bad-transactions/f1/october.bad.csv", null, Instant.now());
		given(this.files.find("f1")).willReturn(Optional.of(file));
		given(this.store.open(S3Location.parse("s3://files/bad-transactions/f1/october.bad.csv")))
			.willReturn(new ByteArrayInputStream("bad\n".getBytes(StandardCharsets.UTF_8)));

		MvcResult started = this.mvc.perform(get("/api/v1/files/f1/bad-records").with(user("alice")))
			.andExpect(request().asyncStarted())
			.andExpect(header().string("Content-Disposition", "attachment; filename=\"october.bad.csv\""))
			.andReturn();
		this.mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andExpect(content().string("bad\n"));
	}

	private static JwtRequestPostProcessor user(final String subject) {
		return jwt().jwt((token) -> token.subject(subject)).authorities(new SimpleGrantedAuthority("ROLE_user"));
	}

	private static JwtRequestPostProcessor admin(final String subject) {
		return jwt().jwt((token) -> token.subject(subject))
			.authorities(new SimpleGrantedAuthority("ROLE_user"), new SimpleGrantedAuthority("ROLE_admin"));
	}

	private static MockMultipartFile csv(final String name) {
		return new MockMultipartFile("file", name, "text/csv",
				"transaction_id,customer_id\nt1,c1\nt2,c2\n".getBytes(StandardCharsets.UTF_8));
	}

	private static ReceivedFile received(final String fileId, final String submittedBy) {
		return new ReceivedFile(fileId, "s3://files/incoming/" + fileId + "/october.csv", "october.csv", null, null,
				"CSV", null, "{}", Instant.now(), List.of(), submittedBy, null);
	}

	private static TrackedFile file(final String fileId, final String submittedBy, final Long expected) {
		ReceivedFile received = new ReceivedFile(fileId, "s3://files/incoming/" + fileId + "/october.csv",
				"october.csv", null, null, "CSV", expected, "{}", Instant.now(), List.of(), submittedBy, null);
		return TrackedFile.queued(received);
	}

	private static PageImpl<TrackedFile> page(final TrackedFile file) {
		return new PageImpl<>(List.of(file), PageRequest.of(0, 20), 1);
	}

}
