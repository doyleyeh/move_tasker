package com.example.movetasker.data.local

import androidx.room.TypeConverter
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.TransferMode

class Converters {
    @TypeConverter
    fun fromFileTypeFilter(filter: FileTypeFilter): String = filter.name

    @TypeConverter
    fun toFileTypeFilter(value: String): FileTypeFilter = FileTypeFilter.valueOf(value)

    @TypeConverter
    fun fromMoveStatus(status: MoveStatus): String = status.name

    @TypeConverter
    fun toMoveStatus(value: String): MoveStatus = MoveStatus.valueOf(value)

    @TypeConverter
    fun fromTransferMode(mode: TransferMode): String = mode.name

    @TypeConverter
    fun toTransferMode(value: String): TransferMode = TransferMode.valueOf(value)

    @TypeConverter
    fun fromConflictPolicy(policy: ConflictPolicy): String = policy.name

    @TypeConverter
    fun toConflictPolicy(value: String): ConflictPolicy = ConflictPolicy.valueOf(value)
}
