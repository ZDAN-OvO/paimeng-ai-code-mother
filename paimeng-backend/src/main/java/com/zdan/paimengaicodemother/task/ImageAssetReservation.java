package com.zdan.paimengaicodemother.task;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import java.util.UUID;

record ImageAssetReservation(UUID taskId, @JsonSerialize(using = ToStringSerializer.class) long imageId,
                             String objectKey, String publicUrl) {
}
