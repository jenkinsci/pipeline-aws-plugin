/*
 * -
 * #%L
 * Pipeline: AWS Steps
 * %%
 * Copyright (C) 2026 Taimos GmbH
 * %%
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * #L%
 */

package de.taimos.pipeline.aws;

import hudson.model.Result;
import org.assertj.core.api.Assertions;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CommonPrefix;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Error;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.paginators.ListObjectsV2Iterable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Execution coverage for s3Delete's folder walk. The v1 implementation drove the listing with
 * listObjects plus listNextBatchOfObjects; v2 uses the paginator, and the mock below hands back a
 * real ListObjectsV2Iterable over the mocked client so the SDK's own paging issues the calls rather
 * than the test faking the sequence.
 */
@WithJenkins
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class S3DeleteStepTests {

	private JenkinsRule jenkinsRule;

	private S3Client s3Client;

	@BeforeEach
	void setupSdk(JenkinsRule rule) {
		this.jenkinsRule = rule;
		this.s3Client = mock(S3Client.class);
		AWSClientFactory.setFactoryDelegate(x -> this.s3Client);
		when(this.s3Client.listObjectsV2Paginator(any(ListObjectsV2Request.class)))
				.thenAnswer(invocation -> new ListObjectsV2Iterable(this.s3Client, invocation.getArgument(0)));
		when(this.s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
				.thenReturn(DeleteObjectsResponse.builder().build());
	}

	@AfterEach
	void tearDownSdk() {
		AWSClientFactory.setFactoryDelegate(null);
	}

	/**
	 * The path is a folder, so the step recurses: the first listing pages twice and reports a
	 * sub-prefix, which is then listed in turn. Every key found across all of that must be deleted.
	 */
	@Test
	void deleteFolderWalksEveryPageAndSubPrefix() throws Exception {
		when(this.s3Client.headObject(any(HeadObjectRequest.class)))
				.thenThrow(NoSuchKeyException.builder().statusCode(404).build());
		when(this.s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
				.thenAnswer(invocation -> {
					ListObjectsV2Request request = invocation.getArgument(0);
					if ("top/".equals(request.prefix())) {
						if (request.continuationToken() == null) {
							return ListObjectsV2Response.builder()
									.contents(S3Object.builder().key("top/one").build())
									.commonPrefixes(CommonPrefix.builder().prefix("top/nested/").build())
									.nextContinuationToken("page2")
									.isTruncated(true)
									.build();
						}
						return ListObjectsV2Response.builder()
								.contents(S3Object.builder().key("top/two").build())
								.build();
					}
					return ListObjectsV2Response.builder()
							.contents(S3Object.builder().key("top/nested/three").build())
							.build();
				});

		WorkflowJob job = this.jenkinsRule.jenkins.createProject(WorkflowJob.class, "s3DeleteFolder");
		job.setDefinition(new CpsFlowDefinition("""
                node {
                  s3Delete(bucket: 'my-bucket', path: 'top/')
                }
                """, true)
		);
		this.jenkinsRule.assertBuildStatusSuccess(job.scheduleBuild2(0));

		ArgumentCaptor<DeleteObjectsRequest> captor = ArgumentCaptor.forClass(DeleteObjectsRequest.class);
		verify(this.s3Client).deleteObjects(captor.capture());
		verify(this.s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
		Assertions.assertThat(captor.getValue().bucket()).isEqualTo("my-bucket");
		Assertions.assertThat(captor.getValue().delete().objects())
				.extracting(ObjectIdentifier::key)
				.containsExactlyInAnyOrder("top/one", "top/two", "top/nested/three");
	}

	/**
	 * DeleteObjects takes at most 1000 keys per request, so a larger folder must be split into
	 * batches - and every key must still be logged and deleted exactly once.
	 */
	@Test
	void deleteFolderBatchesAtMostAThousandKeysPerRequest() throws Exception {
		when(this.s3Client.headObject(any(HeadObjectRequest.class)))
				.thenThrow(NoSuchKeyException.builder().statusCode(404).build());
		List<S3Object> objects = new ArrayList<>();
		for (int i = 0; i < 2500; i++) {
			objects.add(S3Object.builder().key("big/" + i).build());
		}
		when(this.s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
				.thenReturn(ListObjectsV2Response.builder().contents(objects).build());

		WorkflowJob job = this.jenkinsRule.jenkins.createProject(WorkflowJob.class, "s3DeleteBigFolder");
		job.setDefinition(new CpsFlowDefinition("""
                node {
                  s3Delete(bucket: 'my-bucket', path: 'big/')
                }
                """, true)
		);
		WorkflowRun run = this.jenkinsRule.assertBuildStatusSuccess(job.scheduleBuild2(0));

		ArgumentCaptor<DeleteObjectsRequest> captor = ArgumentCaptor.forClass(DeleteObjectsRequest.class);
		verify(this.s3Client, times(3)).deleteObjects(captor.capture());
		Assertions.assertThat(captor.getAllValues())
				.extracting(request -> request.delete().objects().size())
				.containsExactly(1000, 1000, 500);
		Assertions.assertThat(captor.getAllValues())
				.flatExtracting(request -> request.delete().objects())
				.extracting(ObjectIdentifier::key)
				.doesNotHaveDuplicates()
				.hasSize(2500);
		this.jenkinsRule.assertLogContains("Deleting object at s3://my-bucket/big/2499", run);
	}

	/**
	 * DeleteObjects reports per-key failures in its response instead of throwing, so the step has
	 * to turn them into a failure itself - a per-key deleteObject call used to throw.
	 */
	@Test
	void deleteFolderFailsWhenAKeyCannotBeDeleted() throws Exception {
		when(this.s3Client.headObject(any(HeadObjectRequest.class)))
				.thenThrow(NoSuchKeyException.builder().statusCode(404).build());
		when(this.s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
				.thenReturn(ListObjectsV2Response.builder()
						.contents(S3Object.builder().key("top/one").build(), S3Object.builder().key("top/locked").build())
						.build());
		when(this.s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
				.thenReturn(DeleteObjectsResponse.builder()
						.errors(S3Error.builder().key("top/locked").code("AccessDenied").message("Access Denied").build())
						.build());

		WorkflowJob job = this.jenkinsRule.jenkins.createProject(WorkflowJob.class, "s3DeleteDenied");
		job.setDefinition(new CpsFlowDefinition("""
                node {
                  s3Delete(bucket: 'my-bucket', path: 'top/')
                }
                """, true)
		);
		WorkflowRun run = this.jenkinsRule.buildAndAssertStatus(Result.FAILURE, job);
		this.jenkinsRule.assertLogContains("top/locked", run);
		this.jenkinsRule.assertLogContains("AccessDenied", run);
	}

	/**
	 * A path that does not end in "/" is treated as a single object, so the step must head it and
	 * delete only that key - never list.
	 */
	@Test
	void deleteFileDeletesOnlyThatKey() throws Exception {
		when(this.s3Client.headObject(any(HeadObjectRequest.class)))
				.thenReturn(HeadObjectResponse.builder().build());

		WorkflowJob job = this.jenkinsRule.jenkins.createProject(WorkflowJob.class, "s3DeleteFile");
		job.setDefinition(new CpsFlowDefinition("""
                node {
                  s3Delete(bucket: 'my-bucket', path: 'top/one')
                }
                """, true)
		);
		this.jenkinsRule.assertBuildStatusSuccess(job.scheduleBuild2(0));

		verify(this.s3Client).deleteObject(DeleteObjectRequest.builder()
				.bucket("my-bucket").key("top/one").build());
		verify(this.s3Client, never()).listObjectsV2(any(ListObjectsV2Request.class));
	}

	/**
	 * A missing single object is a no-op, not a failure - v1's doesObjectExist guard did the same.
	 */
	@Test
	void deleteFileSkipsAMissingObject() throws Exception {
		when(this.s3Client.headObject(any(HeadObjectRequest.class)))
				.thenThrow(NoSuchKeyException.builder().statusCode(404).build());

		WorkflowJob job = this.jenkinsRule.jenkins.createProject(WorkflowJob.class, "s3DeleteMissing");
		job.setDefinition(new CpsFlowDefinition("""
                node {
                  s3Delete(bucket: 'my-bucket', path: 'top/gone')
                }
                """, true)
		);
		this.jenkinsRule.assertBuildStatusSuccess(job.scheduleBuild2(0));

		verify(this.s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
	}
}
