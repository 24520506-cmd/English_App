package com.englishapp.server.content;

import java.net.URI;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

@Configuration
public class S3StorageConfiguration {
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "app.content.storage-provider", havingValue = "s3")
    S3Client contentS3Client(@Value("${app.content.s3.region:us-east-1}") String region,
            @Value("${app.content.s3.endpoint:}") String endpoint,
            @Value("${app.content.s3.access-key:}") String accessKey,
            @Value("${app.content.s3.secret-key:}") String secretKey,
            @Value("${app.content.s3.path-style:true}") boolean pathStyle) {
        var builder = S3Client.builder().region(Region.of(region))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle).build())
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallAttemptTimeout(Duration.ofSeconds(30)).apiCallTimeout(Duration.ofSeconds(60)).build());
        if (endpoint != null && !endpoint.isBlank()) builder.endpointOverride(URI.create(endpoint));
        if ((accessKey == null || accessKey.isBlank()) != (secretKey == null || secretKey.isBlank()))
            throw new IllegalStateException("CONTENT_S3_ACCESS_KEY and CONTENT_S3_SECRET_KEY must be set together");
        if (accessKey != null && !accessKey.isBlank())
            builder.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)));
        else builder.credentialsProvider(DefaultCredentialsProvider.create());
        return builder.build();
    }
}
