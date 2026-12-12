<p align="center"><img src="Android/Barkfluff.Client.Android/app/src/nightly/res/drawable-nodpi/ic_launcher_artwork_nightly.png" width="88" alt="BarkFluff"></p>
<h1 align="center">BarkFluff</h1>
<p align="center">A federated messenger built with .NET, gRPC, and native and web clients.</p>

**Download** · [Windows](https://storage.barkfluff.com/get/barkfluffwindows/release) · [Android](https://storage.barkfluff.com/get/barkfluffkotlin/release) · [macOS](https://storage.barkfluff.com/get/barkfluffmacos/release)

BarkFluff supports direct and group chats, calls, bots, and file sharing. Each deployment is an independent **node** with its own users and data. Federation lets people on different nodes exchange direct messages and attachments.

## Inside the monorepo

| Area | Source |
| --- | --- |
| Client apps | [Android](Android/) · [Windows](Windows/BarkFluff.Client.WinUI/) · [macOS](Mac/) · [iOS](iOS/) · [Web](Backend/BarkFluff.Web/) |
| Server | [.NET 10 services](Backend/) · [Shared libraries](Shared/) |
| API | [Protobuf contracts](Shared/BarkFluff.Proto/) · [Bot API](Obsidian/BarkFluffVault/Backend/Bots.md) |
| Deployment | [Docker Compose](Docker/) · [Builder for Windows](Tools/BarkFluff.Builder/) |
| Verification | [Test projects](Tests/) · [Testing guide](Obsidian/BarkFluffVault/Testing.md) |

## How a message travels

1. **Connect.** The client gets the node’s service addresses from [Beacon](Obsidian/BarkFluffVault/Backend/Beacon.md).
2. **Send.** [Messages](Obsidian/BarkFluffVault/Backend/Messages.md) stores the message. For a direct chat across nodes, [Federation](Obsidian/BarkFluffVault/Backend/Federation.md) handles delivery to the other node.
3. **Receive.** [Updates](Obsidian/BarkFluffVault/Backend/Updates.md) streams events to connected clients over gRPC.

## Run your own node

Generate a configuration with [Builder](Obsidian/BarkFluffVault/Tools/Builder.md) on Windows, then follow the generated `NEXT_STEPS.md` to deploy the node with Docker Compose.

[Architecture](Obsidian/BarkFluffVault/Architecture.md) · [Project notes](Obsidian/BarkFluffVault/Index.md) · [MIT License](LICENSE)
