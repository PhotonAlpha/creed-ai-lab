package com.creed.resource.migrationrisk.source;

import com.creed.resource.migrationrisk.git.ChangedFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** repo2 = repo1 with {@code cn.iocoder.yudao -> com.acme.lab} and {@code yudao-* -> acme-*}, plus one real move. */
class RenameMappingTest {

    @TempDir
    Path tmp;

    private static void write(Path root, String path, String text) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private static String java(String pkg, String name, String body) {
        return "package " + pkg + ";\n\nimport " + pkg.substring(0, pkg.lastIndexOf('.')) + ".Base;\n\npublic class "
                + name + " {\n" + body + "}\n";
    }

    private void project(Path root, String org, String dir, boolean fixTypo, boolean editOne) throws IOException {
        String path = org.replace('.', '/');
        for (String m : List.of("system", "pay")) {
            write(root, dir + "-" + m + "/pom.xml", "<artifactId>" + dir + "-" + m + "</artifactId>\n");
            write(root, dir + "-" + m + "/src/main/resources/application.yml", "scan: " + org + "." + m + "\n");
            for (int i = 0; i < 6; i++) {
                String body = editOne && m.equals("pay") && i == 0 ? "  int changed;\n" : "";
                write(root, dir + "-" + m + "/src/main/java/" + path + "/" + m + "/C" + m + i + ".java",
                        java(org + "." + m, "C" + m + i, body));
            }
        }
        String social = fixTypo ? "social" : "socail";
        // two classes: enough votes for a directory rule, which a moved package must still not become
        for (String c : List.of("Login", "Logout")) {
            write(root, dir + "-system/src/main/java/" + path + "/system/" + social + "/" + c + ".java",
                    java(org + ".system." + social, c, ""));
        }
        write(root, "pom.xml", "<modules/>\n");
    }

    @Test
    void wholesaleRenameIsReadUnderRepo1NamesButARealMoveIsNot() throws IOException {
        Path a = tmp.resolve("repo1");
        Path b = tmp.resolve("repo2");
        project(a, "cn.iocoder.yudao", "yudao", false, false);
        project(b, "com.acme.lab", "acme", true, true);
        SourceTree repo1 = new DirectoryTree(a, Set.of());
        SourceTree repo2 = new DirectoryTree(b, Set.of());

        RenameMapping mapping = RenameMapping.infer(repo1, repo2);

        assertThat(mapping.packages()).extracting(RenameMapping.Rule::repo1, RenameMapping.Rule::repo2)
                .containsExactly(tuple("cn.iocoder.yudao", "com.acme.lab"));
        assertThat(mapping.directories()).extracting(RenameMapping.Rule::repo1, RenameMapping.Rule::repo2)
                .containsExactlyInAnyOrder(tuple("yudao-system", "acme-system"), tuple("yudao-pay", "acme-pay"));

        MappedTree mapped = new MappedTree(repo2, mapping).prefetch();
        // pom.xml and resources follow the module rename too, not only the Java directories the votes came from
        assertThat(mapped.paths()).contains("yudao-pay/pom.xml", "yudao-pay/src/main/resources/application.yml",
                "yudao-pay/src/main/java/cn/iocoder/yudao/pay/Cpay1.java");
        assertThat(mapped.realPath("yudao-pay/src/main/java/cn/iocoder/yudao/pay/Cpay1.java"))
                .isEqualTo("acme-pay/src/main/java/com/acme/lab/pay/Cpay1.java");

        // only what really differs is left: the edited class, the moved package, the poms' artifactIds
        List<ChangedFile> changes = TreeDiff.diff(mapped, repo1);
        assertThat(changes).extracting(ChangedFile::change, ChangedFile::path).containsExactlyInAnyOrder(
                tuple(ChangedFile.Change.MODIFIED, "yudao-pay/pom.xml"),
                tuple(ChangedFile.Change.MODIFIED, "yudao-system/pom.xml"),
                tuple(ChangedFile.Change.MODIFIED, "yudao-pay/src/main/java/cn/iocoder/yudao/pay/Cpay0.java"),
                tuple(ChangedFile.Change.ADDED, "yudao-system/src/main/java/cn/iocoder/yudao/system/socail/Login.java"),
                tuple(ChangedFile.Change.ADDED, "yudao-system/src/main/java/cn/iocoder/yudao/system/socail/Logout.java"),
                tuple(ChangedFile.Change.DELETED, "yudao-system/src/main/java/cn/iocoder/yudao/system/social/Login.java"),
                tuple(ChangedFile.Change.DELETED, "yudao-system/src/main/java/cn/iocoder/yudao/system/social/Logout.java"));
        assertThat(mapped.read("yudao-system/src/main/resources/application.yml")).contains("scan: cn.iocoder.yudao.system\n");
    }

    @Test
    void noRenameNoMapping() throws IOException {
        Path a = tmp.resolve("repo1");
        Path b = tmp.resolve("repo2");
        project(a, "cn.iocoder.yudao", "yudao", false, false);
        project(b, "cn.iocoder.yudao", "yudao", true, true);

        assertThat(RenameMapping.infer(new DirectoryTree(a, Set.of()), new DirectoryTree(b, Set.of())).isEmpty()).isTrue();
    }

    @Test
    void rewriteKeepsLongerNamesAlone() {
        RenameMapping m = new RenameMapping(List.of(new RenameMapping.Rule("cn.iocoder.yudao", "com.acme.lab", 10)),
                List.of(), 10);
        assertThat(m.rewrite("import com.acme.lab.X; com.acme.labs.Y; x.com.acme.lab.Z; classpath:com/acme/lab/a.xml"))
                .isEqualTo("import cn.iocoder.yudao.X; com.acme.labs.Y; x.com.acme.lab.Z; classpath:cn/iocoder/yudao/a.xml");
    }
}
