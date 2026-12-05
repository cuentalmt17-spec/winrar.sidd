package com.siddhartha.winrar

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.siddhartha.winrar.databinding.ActivityMainBinding
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: FileAdapter

    private val rootStorage: File = Environment.getExternalStorageDirectory()
    private var currentDir: File = rootStorage
    private var optionsVisible = false

    private val manageStorageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshPermissionAndFiles()
    }

    private val legacyPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionAndFiles()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupRecyclerView()
        setupListeners()
        observeServiceState()
        requestNotificationPermissionIfNeeded()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentDir.absolutePath != rootStorage.absolutePath && currentDir.parentFile != null) {
                    navigateTo(currentDir.parentFile!!)
                } else {
                    finish()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionAndFiles()
    }

    private fun setupRecyclerView() {
        adapter = FileAdapter(
            onFolderClick = { item -> navigateTo(item.file) },
            onSelectionChanged = {
                val count = adapter.getSelectedItems().size
                binding.tvSelectionCount.text = if (count == 1) "1 seleccionado" else "$count seleccionados"
            }
        )
        binding.rvFiles.layoutManager = LinearLayoutManager(this)
        binding.rvFiles.adapter = adapter
    }

    private fun setupListeners() {
        binding.btnGrantPermission.setOnClickListener {
            requestStoragePermission()
        }

        binding.btnToggleOptions.setOnClickListener {
            optionsVisible = !optionsVisible
            binding.panelAdvancedOptions.visibility = if (optionsVisible) View.VISIBLE else View.GONE
        }

        binding.btnSelectAll.setOnClickListener {
            adapter.toggleSelectAll()
        }

        binding.btnGoUp.setOnClickListener {
            val parent = currentDir.parentFile
            if (currentDir.absolutePath != rootStorage.absolutePath && parent != null) {
                navigateTo(parent)
            }
        }

        binding.btnStopTask.setOnClickListener {
            val stopIntent = Intent(this, ArchiveService::class.java).apply {
                action = ArchiveService.ACTION_STOP
            }
            startService(stopIntent)
        }

        binding.btnActionExtract.setOnClickListener {
            val selected = adapter.getSelectedItems().filter { it.category == FileCategory.ARCHIVE }
            if (selected.isEmpty()) {
                Toast.makeText(this, "Seleccioná al menos un archivo comprimido", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            launchServiceTask(ArchiveService.ACTION_EXTRACT, selected.map { it.file.absolutePath })
        }

        binding.btnActionSplit.setOnClickListener {
            val selected = adapter.getSelectedItems().filter { it.category == FileCategory.VIDEO_OR_FILE }
            if (selected.isEmpty()) {
                Toast.makeText(this, "Seleccioná al menos un archivo o video para partir", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            launchServiceTask(ArchiveService.ACTION_SPLIT, selected.map { it.file.absolutePath })
        }

        binding.btnActionMerge.setOnClickListener {
            val selected = adapter.getSelectedItems().filter { it.category == FileCategory.SPLIT_FIRST }
            if (selected.isEmpty()) {
                Toast.makeText(this, "Seleccioná una primera parte (.001 / .part.00)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            launchServiceTask(ArchiveService.ACTION_MERGE, selected.map { it.file.absolutePath })
        }
    }

    private fun launchServiceTask(action: String, paths: List<String>) {
        val customDestRaw = binding.etCustomDest.text.toString().trim()
        val resolvedDest = if (customDestRaw.isNotEmpty()) {
            resolveCustomPath(customDestRaw)?.absolutePath ?: ""
        } else {
            ""
        }

        val intent = Intent(this, ArchiveService::class.java).apply {
            this.action = action
            putStringArrayListExtra(ArchiveService.EXTRA_PATHS, ArrayList(paths))
            putExtra(ArchiveService.EXTRA_DEST_DIR, resolvedDest)
            putExtra(ArchiveService.EXTRA_DELETE_SOURCE, binding.switchDeleteSource.isChecked)
            putExtra(ArchiveService.EXTRA_SINGLE_FOLDER, binding.switchSingleFolder.isChecked)
            putExtra(ArchiveService.EXTRA_SPLIT_RAW, binding.etSplitSize.text.toString().trim())
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun resolveCustomPath(input: String): File? {
        val clean = input.removePrefix("/")
        val target = when {
            clean.equals("sdcard", ignoreCase = true) -> rootStorage
            clean.startsWith("sdcard/", ignoreCase = true) -> File(rootStorage, clean.substring(7))
            else -> File(currentDir, clean)
        }
        return if (target.exists() && target.isDirectory) target else null
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            ArchiveService.state.collectLatest { state ->
                if (state.isRunning) {
                    binding.cardProgress.visibility = View.VISIBLE
                    binding.tvProgressStatus.text = state.statusText
                    binding.progressBar.progress = state.progress
                } else {
                    binding.cardProgress.visibility = View.GONE
                    state.finishedMessage?.let { msg ->
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        loadFiles()
                    }
                }
            }
        }
    }

    private fun navigateTo(dir: File) {
        if (dir.exists() && dir.isDirectory && dir.canRead()) {
            currentDir = dir
            loadFiles()
        } else {
            Toast.makeText(this, "No se puede acceder a esta carpeta", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshPermissionAndFiles() {
        if (hasStoragePermission()) {
            binding.cardPermission.visibility = View.GONE
            loadFiles()
        } else {
            binding.cardPermission.visibility = View.VISIBLE
            adapter.submitList(emptyList())
        }
    }

    private fun loadFiles() {
        val displayPath = currentDir.absolutePath
            .replace("/storage/emulated/0", "sdcard")
            .replace("/sdcard", "sdcard")
        binding.tvCurrentPath.text = displayPath

        val list = FileEngine.listDirectory(currentDir)
        adapter.submitList(list)
        binding.tvEmptyState.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.rvFiles.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                manageStorageLauncher.launch(intent)
            } catch (e: Exception) {
                manageStorageLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            legacyPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
