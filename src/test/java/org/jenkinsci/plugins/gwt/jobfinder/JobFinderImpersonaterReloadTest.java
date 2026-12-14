package org.jenkinsci.plugins.gwt.jobfinder;

import static org.assertj.core.api.Assertions.assertThat;

import hudson.model.FreeStyleProject;
import java.util.List;
import jenkins.model.Jenkins;
import jenkins.model.ParameterizedJobMixIn.ParameterizedJob;
import org.jenkinsci.plugins.gwt.GenericTrigger;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Reproduces issue #394: {@code Jenkins.reload()} ("Reload Configuration from Disk") replaces
 * every job object without firing the {@link hudson.model.listeners.ItemListener} callbacks that
 * the cache in {@link JobFinderImpersonater} relies on to stay fresh. Before the fix, a
 * token-authenticated request made after a reload would be resolved against the pre-reload job
 * instance instead of the one Jenkins itself now considers current.
 */
@WithJenkins
class JobFinderImpersonaterReloadTest {

    @Test
    void cacheResolvesToTheLiveJobInstanceAfterReload(final JenkinsRule j) throws Exception {
        final FreeStyleProject project = j.createFreeStyleProject("repro");
        final GenericTrigger genericTrigger = new GenericTrigger(null, null, null);
        genericTrigger.setToken("tok");
        project.addTrigger(genericTrigger);
        project.save();

        final JobFinderImpersonater jobFinderImpersonater = new JobFinderImpersonater();
        assertThat(jobFinderImpersonater.getAllParameterizedJobs(true)) //
                .extracting(ParameterizedJob::getFullName) //
                .contains("repro");

        Jenkins.get().reload();

        final ParameterizedJob liveJob = Jenkins.get().getItemByFullName("repro", ParameterizedJob.class);
        final List<ParameterizedJob> cachedJobs = jobFinderImpersonater.getAllParameterizedJobs(true);

        assertThat(cachedJobs) //
                .filteredOn(job -> "repro".equals(job.getFullName())) //
                .singleElement() //
                .isSameAs(liveJob);
    }
}
