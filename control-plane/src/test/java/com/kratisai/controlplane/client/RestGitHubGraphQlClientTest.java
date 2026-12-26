package com.kratisai.controlplane.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class RestGitHubGraphQlClientTest {

    @Test
    void getReviewThreads_loadsQueryResourceAndParsesTypedResponse() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.github.com");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestGitHubGraphQlClient client = new RestGitHubGraphQlClient(builder.build());

        server.expect(requestTo("https://api.github.com/graphql"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andExpect(jsonPath("$.query").value(org.hamcrest.Matchers.containsString("reviewThreads")))
                .andExpect(jsonPath("$.variables.owner").value("owner"))
                .andExpect(jsonPath("$.variables.repo").value("repo"))
                .andExpect(jsonPath("$.variables.pullNumber").value(42))
                .andExpect(jsonPath("$.variables.after").value("cursor-1"))
                .andRespond(withSuccess("""
                        {
                          "data": {
                            "repository": {
                              "pullRequest": {
                                "reviewThreads": {
                                  "pageInfo": {"hasNextPage": true, "endCursor": "cursor-2"},
                                  "nodes": [
                                    {"isResolved": true, "comments": {"nodes": [{"databaseId": 101}]}},
                                    {"isResolved": false, "comments": {"nodes": [{"databaseId": 102}]}}
                                  ]
                                }
                              }
                            }
                          }
                        }""", MediaType.APPLICATION_JSON));

        GitHubGraphQlClient.ReviewThreadsPage page =
                client.getReviewThreads("owner", "repo", 42, "cursor-1", "Bearer tok");

        assertThat(page.hasNextPage()).isTrue();
        assertThat(page.endCursor()).isEqualTo("cursor-2");
        assertThat(page.threads())
                .containsExactly(
                        new GitHubGraphQlClient.ReviewThread(true, "101"),
                        new GitHubGraphQlClient.ReviewThread(false, "102"));
        server.verify();
    }

    @Test
    void getReviewThreads_returnsEmptyPageWhenResponseContainsErrors() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.github.com");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestGitHubGraphQlClient client = new RestGitHubGraphQlClient(builder.build());

        server.expect(requestTo("https://api.github.com/graphql"))
                .andRespond(withSuccess("""
                        {"errors": [{"message": "forbidden"}]}""", MediaType.APPLICATION_JSON));

        GitHubGraphQlClient.ReviewThreadsPage page = client.getReviewThreads("owner", "repo", 42, null, "Bearer tok");

        assertThat(page.threads()).isEmpty();
        assertThat(page.hasNextPage()).isFalse();
        assertThat(page.endCursor()).isNull();
        server.verify();
    }
}
