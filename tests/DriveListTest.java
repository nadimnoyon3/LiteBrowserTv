import com.lite.browser.DriveList;
import java.nio.file.*;
import java.util.*;
public class DriveListTest {
    public static void main(String[] args) throws Exception {
        String source = Files.readString(Path.of(args[0]));
        String page = Files.readString(Path.of(args[1]));
        String folder = DriveList.folder(source);
        if (folder == null) throw new AssertionError("Missing folder");
        List<String> ids = DriveList.images(page, true);
        if (ids.isEmpty() || DriveList.next(ids, "") != 0 ||
                DriveList.next(ids, ids.get(ids.size()-1)) != 0) throw new AssertionError();
        for (int i = 0; i < ids.size(); i++) {
            if (DriveList.next(ids, ids.get(i)) != (i+1)%ids.size()) throw new AssertionError();
        }
        if (!DriveList.images("<html>Sign in</html>",true).isEmpty()) throw new AssertionError();
        if (!"changedFolder123".equals(DriveList.folder("https://drive.google.com/drive/folders/changedFolder123?usp=sharing"))) throw new AssertionError();
        if (!DriveList.images("https://drive.google.com/file/d/changedFile123/view",false).equals(List.of("changedFile123"))) throw new AssertionError();
        System.out.println("Passed folder changes, direct Drive file, empty listing and rotation through " + ids.size() + " live entries.");
    }
}
