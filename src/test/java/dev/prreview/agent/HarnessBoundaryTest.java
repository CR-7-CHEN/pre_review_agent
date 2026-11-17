package dev.prreview.agent;

import io.agentscope.core.model.Model;
import io.agentscope.core.tool.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HarnessBoundaryTest {
    @TempDir Path dir;
    public static class Example {
        @Tool(name="read_file",description="只读") public String read(){return "ok";}
    }
    @Test void noImplicitHarnessCapabilities() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new Example());
        try (var agent = ReviewHarness.build(mock(Model.class),toolkit,dir,"review",3)) {
            assertThat(agent.getToolkit().getToolNames()).containsExactly("read_file");
        }
    }
}
