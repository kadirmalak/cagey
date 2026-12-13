package io.github.kadirmalak.cagey.docker;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.Test;

public class DockerExecutableTest {

    @Test
    public void Uses_Configured_Path() {
        // A configured path wins even when another docker is on PATH.
        String bin = DockerExecutable.resolve(
                " ~/bin/docker ", "/usr/bin", "/home/me", false, existing("/usr/bin/docker")
        );

        assertThat(bin).isEqualTo("/home/me/bin/docker");
    }

    @Test
    public void Finds_Docker_On_Path() {
        String bin = DockerExecutable.resolve(
                "", "/opt/tools::/usr/bin", "/home/me", false, existing("/usr/bin/docker")
        );

        assertThat(bin).isEqualTo("/usr/bin/docker");
    }

    @Test
    public void Falls_Back_To_Install_Locations() {
        // macOS GUI launch: PATH lacks Docker Desktop's directory.
        String bin = DockerExecutable.resolve(
                null, "/usr/bin:/bin", "/Users/me", false, existing("/Users/me/.docker/bin/docker")
        );

        assertThat(bin).isEqualTo("/Users/me/.docker/bin/docker");
    }

    @Test
    public void Finds_Docker_Exe_On_Windows() {
        String bin = DockerExecutable.resolve(
                "",
                "C:\\Windows;C:\\Program Files\\Docker\\Docker\\resources\\bin",
                "C:\\Users\\me",
                true,
                existing(Path.of("C:\\Program Files\\Docker\\Docker\\resources\\bin", "docker.exe").toString())
        );

        assertThat(bin).isEqualTo(
                Path.of("C:\\Program Files\\Docker\\Docker\\resources\\bin", "docker.exe").toString()
        );
    }

    @Test
    public void Returns_Bare_Name_When_Not_Found() {
        String bin = DockerExecutable.resolve("", "/usr/bin", "/home/me", false, existing());

        assertThat(bin).isEqualTo("docker");
    }

    /** Stands in for the file system: only the given paths exist and are executable. */
    private static Predicate<Path> existing(String... paths) {
        Set<String> present = Set.of(paths);
        return path -> present.contains(path.toString());
    }
}
