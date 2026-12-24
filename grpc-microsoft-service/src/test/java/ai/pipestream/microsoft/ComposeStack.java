package ai.pipestream.microsoft;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs {@code docker compose} on the stack that the environment names with {@code COMPOSE_FILE},
 * {@code COMPOSE_PROJECT_NAME} and {@code COMPOSE_ENV_FILES}, as {@code scripts/live-stack.sh} sets them.
 */
final class ComposeStack {

    /** Freezes a service: it takes connections and answers nothing. */
    void pause(String service) throws IOException, InterruptedException {
        compose("pause", service);
    }

    /** Lets a frozen service go on. */
    void unpause(String service) throws IOException, InterruptedException {
        compose("unpause", service);
    }

    /** Kills a service and starts it again; does not wait until it answers. */
    void restart(String service) throws IOException, InterruptedException {
        compose("restart", "--timeout", "0", service);
    }

    /** Waits until a service that was started is healthy. */
    void ready(String service) throws IOException, InterruptedException {
        compose("up", "--detach", "--no-deps", "--no-recreate", "--wait", "--wait-timeout", "120", service);
    }

    private static void compose(String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("docker", "compose"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int status = process.waitFor();
        if (status != 0) {
            throw new IOException("docker compose " + arguments[0] + " ended with " + status + ": "
                    + output.substring(Math.max(0, output.length() - 500)));
        }
    }
}
