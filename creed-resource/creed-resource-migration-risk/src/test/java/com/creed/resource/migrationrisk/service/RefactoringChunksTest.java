package com.creed.resource.migrationrisk.service;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RefactoringChunksTest {

    private static Set<String> files(String module, int n) {
        Set<String> s = new LinkedHashSet<>();
        for (int i = 0; i < n; i++) {
            s.add(module + "/src/" + module + i + ".java");
        }
        return s;
    }

    @Test
    void smallProjectIsOneRunWithEverything() {
        Set<String> repo1 = files("a", 3);
        Set<String> repo2 = Set.of("a/src/a0.java", "z/src/Only.java");
        assertThat(RefactoringChunks.split(repo1, repo2, Map.of(), 5, 10))
                .singleElement().satisfies(c -> assertThat(c.repo2()).isEqualTo(repo2));
    }

    @Test
    void wholeModulesPackedBiggestFirstWithSameNamedCandidates() {
        Set<String> repo1 = new LinkedHashSet<>();
        repo1.addAll(files("big", 8));
        repo1.addAll(files("mid", 4));
        repo1.addAll(files("small", 2));
        Set<String> repo2 = new LinkedHashSet<>(Set.of("big/src/big0.java", "mid/src/mid0.java", "small/src/small0.java",
                "other/src/Gone.java"));
        // small1.java moved to the big module in repo2: its chunk must still see it
        Map<String, List<String>> byName = Map.of("small1.java", List.of("big/src/x/small1.java"));

        List<RefactoringChunks.Chunk> chunks = RefactoringChunks.split(repo1, repo2, byName, 5, 10);

        assertThat(chunks).extracting(RefactoringChunks.Chunk::modules)
                .containsExactly(List.of("big"), List.of("mid", "small"));
        assertThat(chunks.get(1).repo2()).containsExactlyInAnyOrder("mid/src/mid0.java", "small/src/small0.java",
                "big/src/x/small1.java");
        assertThat(chunks).noneMatch(c -> c.repo2().contains("other/src/Gone.java"));
    }
}
