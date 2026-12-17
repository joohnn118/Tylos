package com.udm.data

import androidx.room.TypeConverter
import com.udm.common.*

class Converters {
    @TypeConverter fun toDownloadStatus(value: String): DownloadStatus = DownloadStatus.valueOf(value)
    @TypeConverter fun fromDownloadStatus(value: DownloadStatus): String = value.name

    @TypeConverter fun toRequestedAction(value: String): RequestedAction = RequestedAction.valueOf(value)
    @TypeConverter fun fromRequestedAction(value: RequestedAction): String = value.name

    @TypeConverter fun toPauseReason(value: String): PauseReason = PauseReason.valueOf(value)
    @TypeConverter fun fromPauseReason(value: PauseReason): String = value.name

    @TypeConverter fun toPriority(value: String): DownloadPriority = DownloadPriority.valueOf(value)
    @TypeConverter fun fromPriority(value: DownloadPriority): String = value.name

    @TypeConverter fun toValidator(value: String): ValidatorType = ValidatorType.valueOf(value)
    @TypeConverter fun fromValidator(value: ValidatorType): String = value.name

    @TypeConverter fun toCategory(value: String): FileCategory = FileCategory.valueOf(value)
    @TypeConverter fun fromCategory(value: FileCategory): String = value.name

    @TypeConverter fun toFinalization(value: String): FinalizationState = FinalizationState.valueOf(value)
    @TypeConverter fun fromFinalization(value: FinalizationState): String = value.name

    @TypeConverter fun toExecutionHost(value: String): ExecutionHost = ExecutionHost.valueOf(value)
    @TypeConverter fun fromExecutionHost(value: ExecutionHost): String = value.name

    @TypeConverter fun toSegmentStatus(value: String): SegmentStatus = SegmentStatus.valueOf(value)
    @TypeConverter fun fromSegmentStatus(value: SegmentStatus): String = value.name

    @TypeConverter fun toNetworkType(value: String): NetworkType = NetworkType.valueOf(value)
    @TypeConverter fun fromNetworkType(value: NetworkType): String = value.name

    @TypeConverter fun toGranularity(value: String): SampleGranularity = SampleGranularity.valueOf(value)
    @TypeConverter fun fromGranularity(value: SampleGranularity): String = value.name

    @TypeConverter fun toScheduleMode(value: String): ScheduleMode = ScheduleMode.valueOf(value)
    @TypeConverter fun fromScheduleMode(value: ScheduleMode): String = value.name

    @TypeConverter fun toErrorClass(value: String?): ErrorClass? = value?.let { ErrorClass.valueOf(it) }
    @TypeConverter fun fromErrorClass(value: ErrorClass?): String? = value?.name
}
