package org.myorg.dispatchpay.voice;

import org.myorg.dispatchpay.voice.VoiceCommandController.SubmitRequest;
import org.myorg.dispatchpay.voice.VoiceCommandService.NewVoiceCommand;

/** Parses voice request bodies exactly as {@link VoiceCommandController} does, for offline sync commands. */
public final class VoiceRequests {

    private VoiceRequests() {
    }

    public static NewVoiceCommand toNewVoiceCommand(SubmitRequest body) {
        return VoiceCommandController.toNewVoiceCommand(body);
    }
}
