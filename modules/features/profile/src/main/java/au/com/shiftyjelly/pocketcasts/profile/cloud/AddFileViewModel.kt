package au.com.shiftyjelly.pocketcasts.profile.cloud

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

// Files are local only: the Pocket Casts files API is not called from here.
@HiltViewModel
class AddFileViewModel @Inject constructor() : ViewModel()
