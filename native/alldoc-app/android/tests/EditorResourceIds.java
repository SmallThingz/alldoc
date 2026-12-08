// Host-side companion to check_compiled_editor.py. Use the AGP runtime R jar, not compile-time stubs.
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;

class EditorResourceIds {
    public static void main(String[] args) throws Exception {
        // No class-path fallback to older app/library R classes.
        try (var r = new URLClassLoader(new URL[]{Path.of(args[0]).toUri().toURL()}, null)) {
            for (int i = 1; i < args.length; ++i) {
                int eq = args[i].indexOf('='), dot = args[i].lastIndexOf('.', eq);
                var field = r.loadClass(args[i].substring(0, dot)).getField(args[i].substring(dot + 1, eq));
                if (field.getType() != int.class || field.getInt(null) != Integer.decode(args[i].substring(eq + 1)))
                    throw new AssertionError("Linked resource ID mismatch: " + args[i]);
            }
            var style = r.loadClass("app.smallthingz.alldoc.R$styleable");
            var handles = (int[]) style.getField("ReaderSelectionArtwork").get(null);
            for (var side : new String[]{"Left", "Right"}) {
                int index = style.getField("ReaderSelectionArtwork_android_textSelectHandle" + side).getInt(null);
                if (handles[index] != (side.equals("Left") ? 0x010102c5 : 0x010102c6))
                    throw new AssertionError("Wrong selection handle: " + side);
            }
        }
    }
}
