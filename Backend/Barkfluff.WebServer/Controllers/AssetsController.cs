using Microsoft.AspNetCore.Mvc;

namespace Barkfluff.WebServer.Controllers
{
    [ApiController]
    public class AssetsController : ControllerBase
    {
        private static readonly Dictionary<string, string> _allowedFiles = new()
        {
            { "barkfluff.windows.png", "image/png" },
            { "barkfluff.web.png", "image/png" },
            { "barkfluff.android.jpg", "image/jpeg" },
            { "orbit-master.png", "image/png" },
            { "orbit-dev.png", "image/png" },
            { "orbit-nightly.png", "image/png" },
            { "channel-nightly.webp", "image/webp" },
            { "channel-dev.webp", "image/webp" },
            { "channel-release.webp", "image/webp" },
            { "linkpreview.png", "image/png" },
            { "cookie-notice.js", "text/javascript" },
            { "domain-notice.js", "text/javascript" },
            { "domain-notice.css", "text/css" },
            { "site-theme.css", "text/css" },
            { "site-header.css", "text/css" },
            { "site-landing.css", "text/css" },
            { "site-landing.js", "text/javascript" },
        };

        // Комплект файлов self-hosted ноды для /selfhosted: compose-файлы, общий .env и конфиг LiveKit.
        private static readonly HashSet<string> _selfhostedKitFiles = new()
        {
            "docker-compose.yml",
            "docker-compose.setup.yml",
            "env.example",
            "livekit.yaml",
        };

        [HttpGet("/selfhosted/kit/{filename}")]
        public IActionResult GetSelfhostedKitFile(string filename)
        {
            if (!_selfhostedKitFiles.Contains(filename))
                return NotFound();

            var filePath = Path.Combine(AppContext.BaseDirectory, "files", "selfhosted", filename);

            if (!System.IO.File.Exists(filePath))
                return NotFound();

            return PhysicalFile(filePath, "text/plain; charset=utf-8");
        }

        [HttpGet("/assets/{filename}")]
        public IActionResult GetAsset(string filename)
        {
            if (!_allowedFiles.TryGetValue(filename, out var contentType))
                return NotFound();

            var filePath = Path.Combine(AppContext.BaseDirectory, "files", filename);

            if (!System.IO.File.Exists(filePath))
                return NotFound();

            var fileBytes = System.IO.File.ReadAllBytes(filePath);
            return File(fileBytes, contentType);
        }
    }
}
