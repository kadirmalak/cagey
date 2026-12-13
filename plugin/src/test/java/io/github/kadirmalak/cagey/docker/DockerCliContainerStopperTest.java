package io.github.kadirmalak.cagey.docker;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.Test;

public class DockerCliContainerStopperTest {

    @Test
    public void Interprets_Zero_Exit_As_Stopped() {
        ContainerStopper.StopResult res = DockerCliContainerStopper.interpretStopOutput(0, "", false);
        assertThat(res).isEqualTo(ContainerStopper.StopResult.stopped());
    }

    @Test
    public void Treats_Missing_Or_Already_Stopped_Container_As_Success() {
        assertThat(DockerCliContainerStopper.interpretStopOutput(
                1,
                "Error response from daemon: No such container: orders-agy",
                false
        )).isEqualTo(ContainerStopper.StopResult.alreadyStopped());

        assertThat(DockerCliContainerStopper.interpretStopOutput(
                1,
                "Error response from daemon: container orders-agy is not running",
                false
        )).isEqualTo(ContainerStopper.StopResult.alreadyStopped());
    }

    @Test
    public void Reports_Failure_On_Docker_Errors_And_Timeouts() {
        ContainerStopper.StopResult daemonErr =
                DockerCliContainerStopper.interpretStopOutput(1, "Cannot connect to the Docker daemon", false);
        assertThat(daemonErr.success()).isFalse();
        assertThat(daemonErr.message()).contains("Cannot connect to the Docker daemon");

        ContainerStopper.StopResult timeout = DockerCliContainerStopper.interpretStopOutput(-1, "", true);
        assertThat(timeout.success()).isFalse();
        assertThat(timeout.message()).contains("Timed out");
    }
}
