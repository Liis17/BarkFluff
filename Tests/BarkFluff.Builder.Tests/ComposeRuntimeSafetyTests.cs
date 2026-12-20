using BarkFluff.Builder;
using Xunit;

namespace BarkFluff.Builder.Tests;

public sealed class ComposeRuntimeSafetyTests
{
    [Theory]
    [InlineData(NginxMode.Compose)]
    [InlineData(NginxMode.ExternalContainer)]
    [InlineData(NginxMode.Host)]
    [InlineData(NginxMode.None)]
    public void AdminPanelRunsWithoutRootOrDockerHostAccess(NginxMode mode)
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = mode;
        var admin = BuilderTestSupport.Block(ComposeGenerator.BuildCompose(model), "admin-panel");

        Assert.DoesNotContain("user: root", admin);
        Assert.DoesNotContain("/var/run/docker.sock", admin);
        Assert.DoesNotContain("docker-compose.yml:/docker-compose.yml", admin);
        Assert.DoesNotContain("./.env:/.env", admin);
        Assert.Contains("container_name: barkfluff-admin-panel", admin);
        Assert.Contains("./admindata:/app/db", admin);
    }

    [Theory]
    [InlineData(NginxMode.Compose)]
    [InlineData(NginxMode.ExternalContainer)]
    public void DockerDnsKeepsStableContainerNamesAndFastConnectionTimeouts(NginxMode mode)
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = mode;
        var compose = ComposeGenerator.BuildCompose(model);
        foreach (var service in new[] { "beacon", "messages", "files", "web" })
        {
            var block = BuilderTestSupport.Block(compose, service);
            Assert.Contains($"container_name: barkfluff-{service}", block);
            Assert.DoesNotContain("stop_grace_period", block);
        }

        var sites = NginxGenerator.BuildFiles(model);
        Assert.Contains("resolver 127.0.0.11 valid=5s", sites["nginx/sites/messages.conf"]);
        Assert.Contains("grpc_connect_timeout 2s;", sites["nginx/sites/messages.conf"]);
        Assert.Contains("proxy_connect_timeout 2s;", sites["nginx/sites/messages.conf"]);
    }

    [Fact]
    public void HostModeKeepsLoopbackUpstreamsWithoutDockerDns()
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = NginxMode.Host;
        var messages = NginxGenerator.BuildFiles(model)["nginx/sites/messages.conf"];

        Assert.DoesNotContain("resolver 127.0.0.11", messages);
        Assert.DoesNotContain("connect_timeout", messages);
    }

    [Fact]
    public void LognaraAgentGetsEnoughShutdownTime()
    {
        var model = BuilderTestSupport.ValidModel();
        model.IncludeLognara = true;
        model.Application("BEACON").LognaraEnable = true;

        var beacon = BuilderTestSupport.Block(ComposeGenerator.BuildCompose(model), "beacon");

        Assert.Contains("stop_grace_period: 90s", beacon);
        Assert.Contains("container_name: barkfluff-beacon", beacon);
    }

    [Fact]
    public void CustomDockerNetworkNameIsUsedByComposeEnvAndNextSteps()
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = NginxMode.ExternalContainer;
        model.DockerNetworkName = "custom-barkfluff-net";

        Assert.Contains("name: ${DOCKER_NETWORK_NAME}", ComposeGenerator.BuildCompose(model));
        Assert.Contains("DOCKER_NETWORK_NAME=\"custom-barkfluff-net\"", ComposeGenerator.BuildEnv(model));
        Assert.Contains("docker network create \"custom-barkfluff-net\"", BuilderNextStepsGenerator.Build(model));
        Assert.Contains("bash ./update-all.sh", BuilderNextStepsGenerator.Build(model));
        Assert.Contains("writable by UID 1654", BuilderNextStepsGenerator.Build(model));
    }

    [Fact]
    public void ExternalContainerInstallsNginxSitesBeforeMainStack()
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = NginxMode.ExternalContainer;

        Assert.Contains("before step 4", BuilderNextStepsGenerator.Build(model));
    }
}
