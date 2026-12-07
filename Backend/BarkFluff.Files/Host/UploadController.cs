using BarkFluff.Files.Features.UploadFile;
using BarkFluff.Files.Persistence;

using Microsoft.AspNetCore.Mvc;

namespace BarkFluff.Files.Host;

public sealed class UploadController : Controller
{
    private readonly UploadFileOperation _uploadFileOperation;

    public UploadController(UploadFileOperation uploadFileOperation)
    {
        _uploadFileOperation = uploadFileOperation;
    }

    [HttpPost("upload/{uploadId}")]
    [RequestSizeLimit(536_870_912)]
    [RequestFormLimits(MultipartBodyLengthLimit = 536_870_912)]
    public async Task<IActionResult> UploadFile([FromRoute] Guid uploadId, [FromForm] IFormFile? file)
    {
        if (file == null || file.Length == 0)
            return BadRequest("Файл не выбран или пустой.");

        var result = await _uploadFileOperation.UploadAsync(
            uploadId,
            () => file.OpenReadStream(),
            file.FileName,
            file.Length,
            HttpContext.RequestAborted);

        if (result.Outcome == UploadClaimOutcome.NotFound)
            return NotFound();
        if (result.Outcome == UploadClaimOutcome.Completed)
            return Ok(new UploadFileResponse(result.ResultFileId!.Value));
        if (result.Outcome == UploadClaimOutcome.Processing)
        {
            Response.Headers.RetryAfter = result.RetryAfterSeconds.ToString();
            return StatusCode(
                StatusCodes.Status409Conflict,
                new UploadStatusResponse(uploadId, "processing", result.RetryAfterSeconds));
        }

        throw new InvalidOperationException($"Unexpected upload claim outcome: {result.Outcome}");
    }

    [HttpGet("upload/{uploadId}/status")]
    public async Task<IActionResult> GetUploadStatus([FromRoute] Guid uploadId)
    {
        var status = await _uploadFileOperation.GetStatusAsync(uploadId, HttpContext.RequestAborted);
        if (status is null)
            return NotFound();

        return Ok(new UploadStatusResponse(
            status.ResultFileId ?? uploadId,
            status.State,
            status.RetryAfterSeconds));
    }
}

public sealed record UploadFileResponse(Guid FileId);

public sealed record UploadStatusResponse(Guid FileId, string State, int RetryAfterSeconds);
