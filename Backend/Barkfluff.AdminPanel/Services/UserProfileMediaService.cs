using BarkFluff.Proto.Files;
using BarkFluff.Proto.Users;

using Google.Protobuf;

namespace Barkfluff.AdminPanel.Services;

public sealed class UserProfileMediaService(
    FilesServerApi.FilesServerApiClient filesClient,
    UsersServerApi.UsersServerApiClient usersClient)
{
    public async Task<UploadAvatarServerResponse> UploadAvatarAsync(long userId, ByteString imageData, string filename)
    {
        var uploadResponse = await filesClient.UploadAvatarServerAsync(new UploadAvatarServerRequest
        {
            ImageData = imageData,
            Filename = filename,
            UserId = userId
        });

        await usersClient.SetProfilePictureServerAsync(new SetProfilePictureServerRequest
        {
            UserId = userId,
            ProfilePictureUrl = uploadResponse.FileUrl,
            ProfilePicturePreviewUrl = uploadResponse.PreviewUrl
        });

        return uploadResponse;
    }

    public async Task<UploadPosterServerResponse> UploadPosterAsync(long userId, ByteString imageData, string filename)
    {
        var uploadResponse = await filesClient.UploadPosterServerAsync(new UploadPosterServerRequest
        {
            ImageData = imageData,
            Filename = filename,
            UserId = userId
        });

        await usersClient.SetProfilePosterServerAsync(new SetProfilePosterServerRequest
        {
            UserId = userId,
            PosterFileId = uploadResponse.FileId
        });

        return uploadResponse;
    }
}
