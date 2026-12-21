package com.transactionaggregation.ingestion.file;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import com.transactionaggregation.ingestion.file.storage.FileFormat;
import com.transactionaggregation.ingestion.file.storage.FileStore;
import com.transactionaggregation.ingestion.file.storage.FileUnavailableException;
import com.transactionaggregation.ingestion.file.storage.S3Location;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * The file API, for users (through the gateway, which relays their access token): upload
 * a file, list their files, follow one's progress, download its bad-transactions file and
 * cancel it. Users see only the files they submitted; the {@code admin} role sees all.
 * Someone else's file answers 404, as if it didn't exist.
 * <p>
 * An upload is stored in S3 and recorded like a file event ({@link FileIntake}), then
 * processed in turn like any other file.
 */
@RestController
@RequestMapping("/api/v1/files")
@Validated
class FileController {

	private static final Logger logger = LoggerFactory.getLogger(FileController.class);

	private static final String ADMIN = "ROLE_admin";

	/** Characters kept in an uploaded file's name; others become {@code _}. */
	private static final Pattern UNSAFE_NAME_CHARACTERS = Pattern.compile("[^A-Za-z0-9._-]");

	private static final int MAX_NAME_LENGTH = 200;

	private final FileTracking files;

	private final FileIntake intake;

	private final FileLifecycle lifecycle;

	private final FileStore store;

	private final JsonMapper jsonMapper;

	private final FileProperties properties;

	FileController(final FileTracking files, final FileIntake intake, final FileLifecycle lifecycle,
			final FileStore store, final JsonMapper jsonMapper, final FileProperties properties) {
		this.files = files;
		this.intake = intake;
		this.lifecycle = lifecycle;
		this.store = store;
		this.jsonMapper = jsonMapper;
		this.properties = properties;
	}

	/**
	 * Uploads a file (CSV or JSON Lines) and queues it for processing.
	 * @param file the file
	 * @param sourceSystem the system it comes from, optional
	 * @param businessDate the business date it's for, optional
	 * @param expectedRecordCount how many records it has, optional: checked when it's
	 * read, and lets its progress be shown in percent
	 * @param jwt the user
	 * @return the file as recorded, {@code 201}
	 */
	@PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	ResponseEntity<FileViews.FileDetails> upload(@RequestParam("file") final MultipartFile file,
			@RequestParam(required = false) final String sourceSystem,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) final LocalDate businessDate,
			@RequestParam(required = false) final Long expectedRecordCount, @AuthenticationPrincipal final Jwt jwt)
			throws IOException {
		if (file.isEmpty()) {
			throw new UploadRejectedException(List.of("file: must not be empty"));
		}
		String name = safeName(file.getOriginalFilename());
		FileFormat format = format(name);
		String fileId = UUID.randomUUID().toString();
		FileProperties.Uploads uploads = this.properties.uploads();
		S3Location location = new S3Location(uploads.bucket(), uploads.prefix() + fileId + "/" + name);
		FileEvent event = new FileEvent(fileId, location.toString(), name, blankToNull(sourceSystem), businessDate,
				format.name(), expectedRecordCount, FileEvent.Action.SUBMIT, jwt.getSubject(), file.getSize());
		List<String> errors = this.intake.validate(event);
		if (!errors.isEmpty()) {
			throw new UploadRejectedException(errors);
		}
		try (InputStream content = file.getInputStream()) {
			this.store.write(location, content, file.getSize(), format.contentType(),
					Map.of("file-id", fileId, "submitted-by", jwt.getSubject()));
		}
		ReceivedFile received = this.intake.describe(fileId, event, this.jsonMapper.writeValueAsString(event),
				Instant.now(), errors);
		this.intake.record(received);
		logger.info("File {} ({}, {} bytes) uploaded by {}", fileId, name, file.getSize(), jwt.getSubject());
		TrackedFile recorded = this.files.find(fileId).orElseThrow();
		return ResponseEntity.created(URI.create("/api/v1/files/" + fileId)).body(FileViews.FileDetails.of(recorded));
	}

	/**
	 * The user's files, newest first; all files for an admin.
	 * @param page the page, from 0
	 * @param size files per page
	 * @param authentication the user
	 * @return the page
	 */
	@GetMapping
	FileViews.FilePage list(@RequestParam(defaultValue = "0") @Min(0) final int page,
			@RequestParam(defaultValue = "20") @Min(1) @Max(100) final int size, final Authentication authentication) {
		String submittedBy = isAdmin(authentication) ? null : subject(authentication);
		return FileViews.FilePage.of(this.files.list(submittedBy, page, size));
	}

	/**
	 * One file, with its progress.
	 * @param fileId the file
	 * @param authentication the user
	 * @return the file
	 */
	@GetMapping("/{fileId}")
	FileViews.FileDetails get(@PathVariable final String fileId, final Authentication authentication) {
		return FileViews.FileDetails.of(visible(fileId, authentication));
	}

	/**
	 * The file's bad-transactions file: the records that couldn't be stored, and why.
	 * @param fileId the file
	 * @param authentication the user
	 * @return the file's content
	 */
	@GetMapping("/{fileId}/bad-records")
	ResponseEntity<StreamingResponseBody> badRecords(@PathVariable final String fileId,
			final Authentication authentication) {
		TrackedFile file = visible(fileId, authentication);
		if (file.badFile() == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File " + fileId + " has no bad-transactions file");
		}
		S3Location location = S3Location.parse(file.badFile());
		FileFormat format = FileFormat.of(file.format(), location.name());
		StreamingResponseBody body = (output) -> {
			try (InputStream content = this.store.open(location)) {
				content.transferTo(output);
			}
		};
		return ResponseEntity.ok()
			.contentType(MediaType.parseMediaType(format.contentType()))
			.header("Content-Disposition", ContentDisposition.attachment().filename(location.name()).build().toString())
			.body(body);
	}

	/**
	 * Cancels a file: at once if it's queued, at its next checkpoint if it's being
	 * processed.
	 * @param fileId the file
	 * @param authentication the user
	 * @return the file, {@code 202}
	 */
	@PostMapping("/{fileId}/cancel")
	ResponseEntity<FileViews.FileDetails> cancel(@PathVariable final String fileId,
			final Authentication authentication) {
		TrackedFile file = visible(fileId, authentication);
		if (file.state().isFinal()) {
			throw new ResponseStatusException(HttpStatus.CONFLICT,
					"File " + fileId + " has already ended " + file.state());
		}
		this.lifecycle.requestCancel(fileId);
		logger.info("File {} cancelled by {}", fileId, subject(authentication));
		return ResponseEntity.accepted().body(FileViews.FileDetails.of(this.files.find(fileId).orElseThrow()));
	}

	@ExceptionHandler(UploadRejectedException.class)
	ProblemDetail uploadRejected(final UploadRejectedException ex) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "The upload isn't valid");
		problem.setProperty("errors", ex.errors);
		return problem;
	}

	@ExceptionHandler(FileUnavailableException.class)
	ProblemDetail fileUnavailable(final FileUnavailableException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
	}

	/** The file, if it exists and the user may see it; otherwise 404. */
	private TrackedFile visible(final String fileId, final Authentication authentication) {
		return this.files.find(fileId)
			.filter((file) -> isAdmin(authentication) || subject(authentication).equals(file.submittedBy()))
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No file " + fileId));
	}

	private static boolean isAdmin(final Authentication authentication) {
		return authentication.getAuthorities().stream().anyMatch((authority) -> ADMIN.equals(authority.getAuthority()));
	}

	private static String subject(final Authentication authentication) {
		return (authentication.getPrincipal() instanceof Jwt jwt) ? jwt.getSubject() : authentication.getName();
	}

	/** The uploaded file's name, without any path and with only safe characters. */
	private static String safeName(final String original) {
		String name = (original != null) ? original : "";
		name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
		name = UNSAFE_NAME_CHARACTERS.matcher(name).replaceAll("_");
		if (name.isBlank() || name.chars().allMatch((c) -> c == '.' || c == '_')) {
			throw new UploadRejectedException(List.of("file: must have a name"));
		}
		return (name.length() > MAX_NAME_LENGTH) ? name.substring(name.length() - MAX_NAME_LENGTH) : name;
	}

	private static FileFormat format(final String name) {
		try {
			return FileFormat.of(null, name);
		}
		catch (IllegalArgumentException ex) {
			throw new UploadRejectedException(List.of("file: " + ex.getMessage()));
		}
	}

	private static String blankToNull(final String value) {
		return (value != null && !value.isBlank()) ? value.strip() : null;
	}

	/** An upload that isn't valid: answered with 400 and what's wrong. */
	static class UploadRejectedException extends RuntimeException {

		private final List<String> errors;

		UploadRejectedException(final List<String> errors) {
			super(String.join("; ", errors));
			this.errors = List.copyOf(errors);
		}

	}

}
