import com.embabel.agent.codemode.prototype.sandbox.live.LocalMedian;
import org.example.codemode.javascript.JavaScriptIsolate;

import java.nio.file.Files;
import java.nio.file.Path;

/** Only the application composition root needs the engine dependency. */
class LocalMedianDemo {
    public static void main(String[] args) throws Exception {
        LocalMedian.prove(
                (source, input) -> Integer.toString(JavaScriptIsolate.evaluate(source, input)),
                Files.createDirectory(Path.of(args[0])));
    }
}
