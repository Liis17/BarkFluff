package com.barkfluff.client.search

import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.FederatedUserProfile
import javax.inject.Inject

/** Backend seam for the standalone search screen. */
interface SearchUsersGateway {
    suspend fun search(query: String): Result<List<UserProfile>>
    suspend fun resolveFederatedUser(fid: String): Result<FederatedUserProfile?> =
        Result.failure(UnsupportedOperationException("Federated lookup is unavailable"))
}

class GrpcSearchUsersGateway @Inject constructor(
    private val userDirectoryGateway: UserDirectoryGateway
) : SearchUsersGateway {
    override suspend fun search(query: String): Result<List<UserProfile>> =
        userDirectoryGateway.search(query)

    override suspend fun resolveFederatedUser(fid: String): Result<FederatedUserProfile?> =
        userDirectoryGateway.resolveFederatedUser(fid)
}
