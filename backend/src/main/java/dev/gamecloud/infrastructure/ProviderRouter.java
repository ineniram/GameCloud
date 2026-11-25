package dev.gamecloud.infrastructure;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.aws.AwsProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

@Component
@Primary
public class ProviderRouter implements InfrastructureProvider {
    private final DockerProvider docker;
    private final ObjectProvider<AwsProvider> aws;

    public ProviderRouter(DockerProvider docker, ObjectProvider<AwsProvider> aws) {
        this.docker = docker;
        this.aws = aws;
    }

    private InfrastructureProvider provider(Server server) {
        if (server.hosting() == Server.Hosting.LOCAL) return docker;
        var cloud = aws.getIfAvailable();
        if (cloud == null) throw new InfrastructureException("AWS hosting is disabled.");
        return cloud;
    }

    public java.util.Optional<dev.gamecloud.operations.PlayerSnapshot> players(Server server, Observation observation) {
        return provider(server).players(server, observation);
    }

    public Observation start(Server server) { return provider(server).start(server); }
    public void stop(Server server) { provider(server).stop(server); }
    public void delete(Server server) { provider(server).delete(server); }
    public boolean deletionComplete(Server server) { return provider(server).deletionComplete(server); }
    public Observation inspect(Server server) { return provider(server).inspect(server); }
    public String logs(Server server, int lines) { return provider(server).logs(server, lines); }
}
