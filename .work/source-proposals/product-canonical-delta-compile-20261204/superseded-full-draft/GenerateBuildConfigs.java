import com.android.build.api.variant.BuildConfigField;
import com.android.build.gradle.internal.generators.BuildConfigData;
import com.android.build.gradle.internal.generators.BuildConfigGenerator;
import java.nio.file.Path;
import java.util.LinkedHashMap;

/** Calls the pinned AGP generator with the checked canonical debug-variant values. */
class GenerateBuildConfigs {
    public static void main(String[] args) throws Exception {
        if (args.length != 6) throw new IllegalArgumentException("Expected destinations, namespace, version and PDF flag");
        var app = new BuildConfigData.Builder(Path.of(args[0]), args[2], "BuildConfig", new LinkedHashMap<>());
        var test = new BuildConfigData.Builder(Path.of(args[1]), args[2] + ".test", "BuildConfig", new LinkedHashMap<>());
        standard(app, args[2]);
        app.addIntField("VERSION_CODE", Integer.parseInt(args[3]));
        app.addStringField("VERSION_NAME", args[4]);
        standard(test, args[2] + ".test");
        for (var variant : new BuildConfigData.Builder[]{app, test}) {
            field(variant, "DIAGRAM_TIMING", "false");
            field(variant, "LIBRARY_OBSERVATION", "false");
            field(variant, "MATH_GRIP_OBSERVATION", "false");
            field(variant, "PDF_PAPER_GRAIN_QUALIFIED", args[5]);
            field(variant, "READER_TIMING", "true");
            new BuildConfigGenerator(variant.build()).generate();
        }
    }

    private static void standard(BuildConfigData.Builder data, String applicationId) {
        data.addItem("DEBUG", new BuildConfigField<>("boolean", "Boolean.parseBoolean(\"true\")", null));
        data.addStringField("APPLICATION_ID", applicationId);
        data.addStringField("BUILD_TYPE", "debug");
    }

    private static void field(BuildConfigData.Builder data, String name, String value) {
        data.addItem(name, new BuildConfigField<>("boolean", value, "Field from default config."));
    }
}
