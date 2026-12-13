using BarkFluff.Builder;
using Xunit;

namespace BarkFluff.Builder.Tests;

public sealed class ZeroDowntimeBuilderTests
{
    private static readonly string[] ZeroDowntimeServices =
    [
        "beacon", "files", "identity", "messages", "notification", "users", "fast-auth", "updates",
        "onliner", "federation", "cloud-messaging", "web", "developers", "calls", "bots"
    ];

    [Theory]
    [InlineData(NginxMode.Compose)]
    [InlineData(NginxMode.ExternalContainer)]
    public void DockerDnsModesDropContainerNameAndSetStopGraceForZeroDowntimeServices(NginxMode mode)
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = mode;
        var compose = ComposeGenerator.BuildCompose(model);

        foreach (var service in ZeroDowntimeServices)
        {
            var block = BuilderTestSupport.Block(compose, service);
            Assert.DoesNotContain("container_name:", block);
            Assert.Contains("stop_grace_period: 45s", block);
        }

        var admin = BuilderTestSupport.Block(compose, "admin-panel");
        Assert.Contains("container_name: barkfluff-admin-panel", admin);
        Assert.DoesNotContain("stop_grace_period", admin);
        Assert.Contains("container_name: barkfluff-settings", BuilderTestSupport.Block(compose, "settings"));
    }

    [Theory]
    [InlineData(NginxMode.Compose, true)]
    [InlineData(NginxMode.ExternalContainer, true)]
    [InlineData(NginxMode.Host, false)]
    [InlineData(NginxMode.None, false)]
    public void ZeroDowntimeFlagIsSetOnlyForDockerDnsModes(NginxMode mode, bool enabled)
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = mode;
        var admin = BuilderTestSupport.Block(ComposeGenerator.BuildCompose(model), "admin-panel");

        Assert.Equal(enabled, admin.Contains("Deploy__ZeroDowntime: \"true\"", StringComparison.Ordinal));
    }

    [Theory]
    [InlineData(NginxMode.Host)]
    [InlineData(NginxMode.None)]
    public void HostAndNoneModesKeepContainerNamesAndDefaultStop(NginxMode mode)
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = mode;
        var compose = ComposeGenerator.BuildCompose(model);

        foreach (var service in ZeroDowntimeServices)
        {
            var block = BuilderTestSupport.Block(compose, service);
            Assert.Contains($"container_name: barkfluff-{service}", block);
            Assert.DoesNotContain("stop_grace_period", block);
        }
    }

    [Fact]
    public void LognaraKeepsItsLongerStopGraceInDockerDnsModes()
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = NginxMode.Compose;
        model.SetGlobalLognara(true);

        var block = BuilderTestSupport.Block(ComposeGenerator.BuildCompose(model), "beacon");

        Assert.Contains("stop_grace_period: 90s", block);
        Assert.DoesNotContain("stop_grace_period: 45s", block);
    }

    [Fact]
    public void DockerDnsSitesUseShortResolverAndConnectTimeoutsOnlyForZeroDowntimeSites()
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = NginxMode.Compose;
        var files = NginxGenerator.BuildFiles(model);

        var messages = files["nginx/sites/messages.conf"];
        Assert.Contains("resolver 127.0.0.11 valid=5s", messages);
        Assert.Contains("grpc_connect_timeout 2s;", messages);
        Assert.Contains("proxy_connect_timeout 2s;", messages);

        var adminPanel = files["nginx/sites/admin-panel.conf"];
        Assert.Contains("resolver 127.0.0.11 valid=5s", adminPanel);
        Assert.DoesNotContain("connect_timeout", adminPanel);
    }

    [Fact]
    public void HostModeNginxKeepsResolverAndTimeoutsUnchanged()
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = NginxMode.Host;
        var messages = NginxGenerator.BuildFiles(model)["nginx/sites/messages.conf"];

        Assert.DoesNotContain("resolver 127.0.0.11", messages);
        Assert.DoesNotContain("connect_timeout", messages);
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
    }

    [Fact]
    public void ExternalContainerInstallsNginxSitesBeforeMainStack()
    {
        var model = BuilderTestSupport.ValidModel();
        model.NginxMode = NginxMode.ExternalContainer;

        Assert.Contains("before step 4", BuilderNextStepsGenerator.Build(model));
    }
}
