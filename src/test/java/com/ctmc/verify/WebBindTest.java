package com.ctmc.verify;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WebBindTest {
    @Test void multilineRewards(){
        String prefix="give {player} diamond\ntell {player} ";
        String full=prefix+"箱".repeat(10000-prefix.length());
        assertTrue(CTMCVerify.validWebReward(full));
        assertFalse(CTMCVerify.validWebReward(full+"a"));
        assertFalse(CTMCVerify.validWebReward(prefix+"ok\ngive @a diamond"));
        assertFalse(CTMCVerify.validWebReward("wb prize get {player}"));
    }

    @Test void permissionsAndCompletions() {
        assertEquals(List.of("bind","sync","prize","help"), CTMCVerify.completions(false,new String[]{""}));
        assertEquals(List.of("reload"), CTMCVerify.completions(true,new String[]{"re"}));
        assertEquals(List.of("roll","get"), CTMCVerify.completions(false,new String[]{"prize",""}));
    }

    @Test void storageLayouts(@TempDir Path root) throws Exception {
        UUID uuid = UUID.randomUUID();
        assertEquals(root.resolve("playerdata/"+uuid+".dat"), CTMCVerify.playerFile(root,uuid));
        Files.createFile(root.resolve("level.dat"));
        Path data = Files.createDirectories(root.resolve("players/data"));
        Path modern = Files.createFile(data.resolve(uuid+".dat"));
        Path nested = Files.createDirectories(root.resolve("dimensions/minecraft/overworld"));
        assertEquals(root, CTMCVerify.resolveRoot(nested,root.getParent()));
        assertEquals(modern, CTMCVerify.playerFile(root,uuid));
    }
}
