package org.codingmatters.poom.ci.runners.pipeline;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.Optional;

import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThat;

public class FlexioFlowVersionTest {

    @Rule
    public TemporaryFolder dir = new TemporaryFolder();

    private File sources(String flexioFlow) throws Exception {
        File sources = this.dir.newFolder();
        if (flexioFlow != null) {
            Files.writeString(new File(sources, "flexio-flow.yml").toPath(), flexioFlow);
        }
        return sources;
    }

    @Test
    public void givenDevLevel__thenVersionIsSuffixedWithDev() throws Exception {
        assertThat(FlexioFlowVersion.read(this.sources("level: dev\nschemes:\n- maven\ntopics: []\nversion: 1.9.0\n")), is(Optional.of("1.9.0-dev")));
    }

    @Test
    public void givenStableLevel__thenVersionAsIs() throws Exception {
        assertThat(FlexioFlowVersion.read(this.sources("level: stable\nversion: 1.8.0\n")), is(Optional.of("1.8.0")));
    }

    @Test
    public void givenNoLevel__thenVersionAsIs() throws Exception {
        assertThat(FlexioFlowVersion.read(this.sources("version: 1.8.0\n")), is(Optional.of("1.8.0")));
    }

    @Test
    public void givenNoFile__thenEmpty() throws Exception {
        assertThat(FlexioFlowVersion.read(this.sources(null)), is(Optional.empty()));
    }

    @Test
    public void givenNoVersion__thenEmpty() throws Exception {
        assertThat(FlexioFlowVersion.read(this.sources("level: dev\n")), is(Optional.empty()));
    }

    @Test
    public void givenInvalidYaml__thenEmpty() throws Exception {
        assertThat(FlexioFlowVersion.read(this.sources("version: [\n")), is(Optional.empty()));
    }

    @Test
    public void givenBlankVersion__thenEmpty() throws Exception {
        assertThat(FlexioFlowVersion.read(this.sources("version: ''\n")), is(Optional.empty()));
    }

    @Test
    public void givenNonTextVersion__thenEmpty() throws Exception {
        assertThat(FlexioFlowVersion.read(this.sources("version:\n  major: 1\n")), is(Optional.empty()));
    }
}
