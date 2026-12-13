package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityAccountSettingsBinding
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.utils.AvatarLoader
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yalantis.ucrop.UCrop
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class AccountSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAccountSettingsBinding
    private lateinit var globalParam: GlobalParam
    @javax.inject.Inject lateinit var userProfileGateway: UserProfileGateway
    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    @javax.inject.Inject lateinit var authGateway: com.barkfluff.client.domain.gateway.AuthGateway

    companion object {
        private const val TAG = "AccountSettingsActivity"
    }

    private var saving = false

    private val pickMedia = AppLockGate.registerActivityResult(this, ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startUCrop(uri)
        }
    }

    private val ucropLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = UCrop.getOutput(result.data!!)
            if (uri != null) {
                uploadAvatar(uri)
            }
        } else if (result.resultCode == UCrop.RESULT_ERROR) {
            val error = UCrop.getError(result.data!!)
            Toast.makeText(this, getString(R.string.settings_error_detail, error?.message.orEmpty()), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityAccountSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        revealSetting(binding.root)

        globalParam = GlobalParam(this)

        setupToolbar()
        setupClickListeners()
        loadAvatar()
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun setupClickListeners() {
        binding.buttonChangePhoto.setOnClickListener {
            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }

        with(binding) {
            textFirstName.setText(globalParam.firstName)
            textLastName.setText(globalParam.lastName)
            textUsername.setText(globalParam.userName)
            textBio.setText(globalParam.description)
            listOf(textFirstName, textLastName, textUsername, textBio).forEach { field ->
                field.doAfterTextChanged { updateSaveButton() }
            }
            buttonSave.setOnClickListener { saveProfile() }
            updateSaveButton()
        }

        binding.buttonLogout.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.account_logout_title)
                .setMessage(R.string.account_logout_message)
                .setPositiveButton(R.string.account_logout_action) { _, _ ->
                    lifecycleScope.launch {
                        com.barkfluff.client.utils.LogoutHelper.performFullLogout(this@AccountSettingsActivity, authGateway)
                    }
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }
    }

    private fun loadAvatar() {
        val displayName = getString(
            R.string.register_full_name_format,
            globalParam.firstName,
            globalParam.lastName
        ).trim()

        val urlToUse = globalParam.profilePictureUrl

        if (urlToUse.isNotBlank()) {
            AvatarLoader.load(
                imageView = binding.avatarImage,
                placeholderView = binding.avatarPlaceholder,
                avatarUrl = urlToUse,
                displayName = displayName,
                userId = globalParam.userId
            )
        } else {
            val fileId = globalParam.pictureFileId
            if (fileId.isNotEmpty()) {
                AvatarLoader.loadByFileId(
                    binding.avatarImage,
                    binding.avatarPlaceholder,
                    fileId,
                    displayName,
                    globalParam.userId,
                    size = 192
                ) {
                    val result = fileMediaGateway.downloadUrl(fileId)
                    if (result.isSuccess) result.getOrNull() else null
                }
            } else {
                AvatarLoader.showPlaceholder(binding.avatarPlaceholder, displayName, globalParam.userId)
                binding.avatarImage.visibility = View.GONE
                binding.avatarPlaceholder.visibility = View.VISIBLE
            }
        }
    }

    private fun updateSaveButton() = with(binding) {
        val first = textFirstName.text.toString().trim()
        val username = textUsername.text.toString().trim()
        buttonSave.isEnabled = !saving && first.isNotEmpty() && username.isNotEmpty() && (
            first != globalParam.firstName || textLastName.text.toString().trim() != globalParam.lastName ||
                username != globalParam.userName || textBio.text.toString().trim() != globalParam.description
            )
    }

    private fun saveProfile() {
        val first = binding.textFirstName.text.toString().trim()
        val last = binding.textLastName.text.toString().trim()
        val username = binding.textUsername.text.toString().trim()
        val bio = binding.textBio.text.toString().trim()
        saving = true
        updateSaveButton()
        lifecycleScope.launch {
            try {
                if (username != globalParam.userName) {
                    if (userDirectoryGateway.checkUsername(username).getOrThrow()) {
                        binding.textUsername.error = getString(R.string.account_username_taken)
                        binding.textUsername.requestFocus()
                        return@launch
                    }
                    userProfileGateway.changeUsername(username).getOrThrow()
                    globalParam.userName = username
                }
                if (first != globalParam.firstName || last != globalParam.lastName) {
                    userProfileGateway.changeName(first, last).getOrThrow()
                    globalParam.firstName = first
                    globalParam.lastName = last
                    loadAvatar()
                }
                if (bio != globalParam.description) {
                    userProfileGateway.changeBio(bio).getOrThrow()
                    globalParam.description = bio
                }
                currentFocus?.clearFocus()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Toast.makeText(
                    this@AccountSettingsActivity,
                    getString(R.string.settings_error_detail, error.message.orEmpty()),
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                saving = false
                updateSaveButton()
            }
        }
    }

    private fun startUCrop(uri: Uri) {
        val destinationUri = Uri.fromFile(File(cacheDir, "cropped_avatar_${System.currentTimeMillis()}.jpg"))

        val options = UCrop.Options().apply {
            setCompressionFormat(Bitmap.CompressFormat.JPEG)
            setCompressionQuality(80)
            setToolbarColor(getColor(android.R.color.white))
            setStatusBarColor(getColor(android.R.color.black))
            withAspectRatio(1f, 1f)
            withMaxResultSize(512, 512)
        }

        val uCrop = UCrop.of(uri, destinationUri)
            .withAspectRatio(1f, 1f)
            .withMaxResultSize(512, 512)
            .withOptions(options)

        ucropLauncher.launch(uCrop.getIntent(this))
    }

    private fun uploadAvatar(uri: Uri) {
        try {
            val inputStream = contentResolver.openInputStream(uri)
            val bitmap = BitmapFactory.decodeStream(inputStream)
            inputStream?.close()

            val outputStream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 80, outputStream)
            val bytes = outputStream.toByteArray()

            lifecycleScope.launch {
                try {
                    val uploadResult = userProfileGateway.uploadAvatar(bytes)
                    if (uploadResult.isSuccess) {
                        val fileId = uploadResult.getOrNull()!!
                        Log.d(TAG, "Аватар загружен, fileId: $fileId")

                        val setResult = userProfileGateway.setProfilePicture(fileId)
                        if (setResult.isSuccess) {
                            // Обновляем данные пользователя
                            val userDataResult = userProfileGateway.currentUser()
                            if (userDataResult.isSuccess) {
                                val userData = userDataResult.getOrNull()!!
                                globalParam.pictureFileId = userData.profilePictureFileId
                                globalParam.picturePreviewFileId = userData.profilePicturePreviewFileId
                                globalParam.picturePreviewUrl = userData.profilePicturePreviewUrl
                                globalParam.profilePictureUrl = userData.profilePictureUrl
                            }
                            loadAvatar()
                            Toast.makeText(this@AccountSettingsActivity, R.string.account_avatar_updated, Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@AccountSettingsActivity, R.string.account_avatar_set_error, Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(this@AccountSettingsActivity, getString(R.string.account_avatar_upload_error, uploadResult.exceptionOrNull()?.message.orEmpty()), Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Ошибка загрузки аватара", e)
                    Toast.makeText(this@AccountSettingsActivity, R.string.account_avatar_load_error, Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка чтения изображения", e)
            Toast.makeText(this, R.string.account_image_read_error, Toast.LENGTH_SHORT).show()
        }
    }
}
