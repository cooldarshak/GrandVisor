package app.grandvisor.playerpilot;
import java.io.File;
import java.io.IOException;
import java.util.UUID;

/** Rotate before writing a new run; never delete an earlier failure. */
final class PilotArchive {
    private PilotArchive(){}
    static void rotate(File files) throws IOException {
        File current=new File(files,"pilot-run");
        if(!current.exists())return;
        File history=new File(files,"pilot-history");
        if(!history.isDirectory()&&!history.mkdirs())throw new IOException("Cannot create pilot history");
        File destination=new File(history,"run-"+UUID.randomUUID());
        if(!current.renameTo(destination))throw new IOException("Cannot preserve previous pilot run");
    }
}
