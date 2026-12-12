package com.barkfluff.client.search

import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.FederatedUserProfile
import javax.inject.Inject

/** Backend seam for the standalone search screen. */
interface SearchUsersGateway {
    suspend fun search(query: String): Result<List<UserProfile>>
    suspend fun getRecentProfiles(limit: Int = 20): Result<List<UserProfile>> =
        Result.failure(UnsupportedOperationException("Recent profiles are unavailable"))
    suspend fun addRecentProfile(userId: Long): Result<Unit> =
        Result.failure(UnsupportedOperationException("Recent profiles are unavailable"))
    suspend fun removeRecentProfile(userId: Long): Result<Unit> =
        Result.failure(UnsupportedOperationException("Recent profiles are unavailable"))
    suspend fun resolveFederatedUser(fid: String): Result<FederatedUserProfile?> =
        Result.failure(UnsupportedOperationException("Federated lookup is unavailable"))
}

class GrpcSearchUsersGateway @Inject constructor(
    private val userDirectoryGateway: UserDirectoryGateway
) : SearchUsersGateway {
    override suspend fun search(query: String): Result<List<UserProfile>> =
        userDirectoryGateway.search(query)

    override suspend fun getRecentProfiles(limit: Int): Result<List<UserProfile>> =
        userDirectoryGateway.getRecentProfiles(limit)

    override suspend fun addRecentProfile(userId: Long): Result<Unit> =
        userDirectoryGateway.addRecentProfile(userId)

    override suspend fun removeRecentProfile(userId: Long): Result<Unit> =
        userDirectoryGateway.removeRecentProfile(userId)

    override suspend fun resolveFederatedUser(fid: String): Result<FederatedUserProfile?> =
        userDirectoryGateway.resolveFederatedUser(fid)
}
