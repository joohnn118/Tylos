package com.udm.ui

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.udm.TylosApp
import com.udm.data.LocaleMirror
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
abstract class UdmActivity : AppCompatActivity() {

    @Inject lateinit var localeMirror: Lazy<LocaleMirror>

    override fun onResume() {
        super.onResume()
        if ((application as? TylosApp)?.isPrivateBrowserProcess() != true) {
            lifecycleScope.launch { localeMirror.get().refresh() }
        }
    }
}
