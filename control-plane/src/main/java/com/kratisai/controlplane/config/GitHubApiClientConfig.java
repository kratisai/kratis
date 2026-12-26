package com.kratisai.controlplane.config;

import com.kratisai.controlplane.client.GitHubApiClient;
import com.kratisai.controlplane.client.GitHubGraphQlClient;
import com.kratisai.controlplane.client.RestGitHubGraphQlClient;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

@Configuration
public class GitHubApiClientConfig {

    @Bean
    public GitHubApiClient gitHubApiClient() {
        RestClient restClient = buildGitHubRestClient();
        RestClientAdapter adapter = RestClientAdapter.create(restClient);
        HttpServiceProxyFactory factory =
                HttpServiceProxyFactory.builderFor(adapter).build();

        return factory.createClient(GitHubApiClient.class);
    }

    @Bean
    public GitHubGraphQlClient gitHubGraphQlClient() {
        return new RestGitHubGraphQlClient(buildGitHubRestClient());
    }

    private static RestClient buildGitHubRestClient() {
        HttpClient httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(15));
        return RestClient.builder()
                .baseUrl("https://api.github.com")
                .requestFactory(requestFactory)
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github.v3+json")
                .build();
    }
}
