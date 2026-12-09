package com.kratisai.controlplane.client;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.PostExchange;
import org.springframework.web.util.UriBuilderFactory;

/**
 * HTTP interface for the GitLab REST API v4.
 *
 * <p>GitLab can be self-hosted, so each call receives a {@link UriBuilderFactory} for the instance
 * base while the paths stay declarative. The template engine encodes path variables, producing the
 * {@code %2F} required for project namespace paths.
 */
public interface GitLabApiClient {

    @GetExchange("/api/v4/projects")
    ResponseEntity<String> getProjects(
            UriBuilderFactory baseUri,
            @RequestParam("membership") boolean membership,
            @RequestParam("simple") boolean simple,
            @RequestParam("per_page") int perPage,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/user")
    ResponseEntity<String> getUser(UriBuilderFactory baseUri, @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/groups/{group}")
    ResponseEntity<String> getGroup(
            UriBuilderFactory baseUri,
            @PathVariable("group") String group,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/projects/{project}")
    ResponseEntity<String> getProject(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/projects/{project}/repository/commits")
    ResponseEntity<String> getCommits(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @RequestParam("per_page") int perPage,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/projects/{project}/repository/files/{path}/raw")
    ResponseEntity<String> getRawFile(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @PathVariable("path") String path,
            @RequestParam("ref") String ref,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/projects/{project}/merge_requests/{iid}")
    ResponseEntity<String> getMergeRequest(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @PathVariable("iid") long iid,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/projects/{project}/merge_requests")
    ResponseEntity<String> listMergeRequests(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @RequestParam("source_branch") String sourceBranch,
            @RequestParam("state") String state,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @PostExchange("/api/v4/projects/{project}/merge_requests")
    ResponseEntity<String> createMergeRequest(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @RequestBody Map<String, Object> body,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/projects/{project}/merge_requests/{iid}/discussions")
    ResponseEntity<String> getDiscussions(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @PathVariable("iid") long iid,
            @RequestParam("per_page") int perPage,
            @RequestParam("page") int page,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/projects/{project}/merge_requests/{iid}/pipelines")
    ResponseEntity<String> getMergeRequestPipelines(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @PathVariable("iid") long iid,
            @RequestParam("per_page") int perPage,
            @RequestParam("page") int page,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/projects/{project}/pipelines/{pipelineId}/jobs")
    ResponseEntity<String> getPipelineJobs(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @PathVariable("pipelineId") long pipelineId,
            @RequestParam("per_page") int perPage,
            @RequestParam("page") int page,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @GetExchange("/api/v4/projects/{project}/jobs/{jobId}/trace")
    ResponseEntity<String> getJobTrace(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @PathVariable("jobId") long jobId,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @PostExchange("/api/v4/projects/{project}/merge_requests/{iid}/discussions/{discussionId}/notes")
    ResponseEntity<String> replyToDiscussion(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @PathVariable("iid") long iid,
            @PathVariable("discussionId") String discussionId,
            @RequestBody Map<String, Object> body,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @PostExchange("/api/v4/projects/{project}/merge_requests/{iid}/notes")
    ResponseEntity<String> createMergeRequestNote(
            UriBuilderFactory baseUri,
            @PathVariable("project") String project,
            @PathVariable("iid") long iid,
            @RequestBody Map<String, Object> body,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);

    @PostExchange("/api/v4/projects")
    ResponseEntity<String> createProject(
            UriBuilderFactory baseUri,
            @RequestBody Map<String, Object> body,
            @RequestHeader("PRIVATE-TOKEN") String privateToken);
}
