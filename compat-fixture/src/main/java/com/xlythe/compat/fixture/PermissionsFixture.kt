// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import com.xlythe.compose.camera.Permissions

fun permissionsMembers() {
    read<Array<String>>(Permissions.REQUIRED_PERMISSIONS)
    read<Array<String>>(Permissions.OPTIONAL_PERMISSIONS)
}
