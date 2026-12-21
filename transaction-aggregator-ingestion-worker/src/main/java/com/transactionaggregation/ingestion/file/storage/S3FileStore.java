package com.transactionaggregation.ingestion.file.storage;

import java.io.InputStream;
import java.util.Map;

import com.transactionaggregation.ingestion.file.FileProperties;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * Files in S3, or an S3-compatible store when an endpoint is configured. Credentials are
 * the configured access key (from secrets) when given, otherwise the AWS SDK's default
 * chain (environment, profile, container or instance role). Downloads ask S3 to validate
 * the object's checksum, so a file corrupted in transit fails instead of being ingested.
 */
@Component
class S3FileStore implements FileStore, DisposableBean {

	private final S3Client s3;

	S3FileStore(final FileProperties properties) {
		FileProperties.S3 config = properties.s3();
		S3ClientBuilder builder = S3Client.builder()
			.region(Region.of(config.region()))
			.httpClientBuilder(UrlConnectionHttpClient.builder())
			.forcePathStyle(config.pathStyleAccess());
		if (config.endpoint() != null) {
			builder.endpointOverride(config.endpoint());
		}
		if (config.hasCredentials()) {
			builder.credentialsProvider(StaticCredentialsProvider
				.create(AwsBasicCredentials.create(config.accessKeyId(), config.secretAccessKey())));
		}
		this.s3 = builder.build();
	}

	@Override
	public InputStream open(final S3Location location) {
		try {
			return this.s3.getObject((request) -> request.bucket(location.bucket())
				.key(location.key())
				.checksumMode(ChecksumMode.ENABLED));
		}
		catch (NoSuchKeyException | NoSuchBucketException ex) {
			throw new FileUnavailableException(location + " doesn't exist", ex);
		}
		catch (S3Exception ex) {
			if (ex.statusCode() == 403) {
				throw new FileUnavailableException("No permission to read " + location, ex);
			}
			throw ex;
		}
	}

	@Override
	public void write(final S3Location location, final byte[] content, final String contentType,
			final Map<String, String> metadata) {
		this.s3.putObject((request) -> request.bucket(location.bucket())
			.key(location.key())
			.contentType(contentType)
			.metadata(metadata), RequestBody.fromBytes(content));
	}

	@Override
	public void write(final S3Location location, final InputStream content, final long length, final String contentType,
			final Map<String, String> metadata) {
		this.s3.putObject((request) -> request.bucket(location.bucket())
			.key(location.key())
			.contentType(contentType)
			.metadata(metadata), RequestBody.fromInputStream(content, length));
	}

	@Override
	public void destroy() {
		this.s3.close();
	}

}
