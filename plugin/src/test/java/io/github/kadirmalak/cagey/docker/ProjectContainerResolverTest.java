package io.github.kadirmalak.cagey.docker;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.Test;

public class ProjectContainerResolverTest {

    @Test
    public void Names_Container_After_Project_Directory() {
        ResolvedContainer resolved = ProjectContainerResolver.resolveContainer(
                "/Users/kadir/dev/myproject/",
                "/workspace"
        );

        assertThat(resolved).isEqualTo(new ResolvedContainer("cagey_myproject", "/workspace"));
    }

    @Test
    public void Replaces_Characters_Docker_Rejects() {
        assertThat(ProjectContainerResolver.containerNameFor("/Users/kadir/dev/My Project (2)"))
                .isEqualTo("cagey_My-Project--2-");
        assertThat(ProjectContainerResolver.containerNameFor("C:\\work\\api.v2_x"))
                .isEqualTo("cagey_api.v2_x");
    }

    @Test
    public void Has_No_Container_Without_A_Directory_Name() {
        assertThat(ProjectContainerResolver.resolveContainer(null, "/workspace")).isNull();
        assertThat(ProjectContainerResolver.containerNameFor("/")).isNull();
    }

    @Test
    public void Normalizes_Windows_Separators_And_Trailing_Slashes() {
        assertThat(ProjectContainerResolver.normalizeProjectPath("C:\\work\\proj\\")).isEqualTo("C:/work/proj");
        assertThat(ProjectContainerResolver.normalizeProjectPath("///")).isEqualTo("/");
    }

    @Test
    public void Expands_Leading_Tilde_To_User_Home() {
        assertThat(ProjectContainerResolver.expandUserHome("~/.docker/bin/docker", "/Users/kadir"))
                .isEqualTo("/Users/kadir/.docker/bin/docker");
        assertThat(ProjectContainerResolver.expandUserHome("/usr/local/bin/docker", "/Users/kadir"))
                .isEqualTo("/usr/local/bin/docker");
    }
}
