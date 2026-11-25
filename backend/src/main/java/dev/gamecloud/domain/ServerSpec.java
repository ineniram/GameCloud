package dev.gamecloud.domain;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record ServerSpec(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9 _.-]{0,47}",
                message = "use 1–48 characters starting with a letter or number") String name,
        @NotBlank String version,
        @Min(1024) @Max(4096) int memoryMib,
        @Min(1) @Max(20) int maxPlayers,
        @AssertTrue(message = "accept the Minecraft EULA to create a server") boolean eulaAccepted,
        Server.Hosting hosting, String region, String instanceType,
        @jakarta.validation.constraints.Size(max = 20) java.util.List<String> players, boolean costAccepted, java.util.UUID restoreBackupId
) {}
