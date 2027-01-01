package it.habix.confirm;

import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.car.app.CarAppService;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.validation.HostValidator;

/**
 * Android Auto (categoria IOT): shortcut Habix e stato casa sullo
 * schermo dell'auto, con lo stesso abbinamento del telefono.
 * Dichiarato nel manifest con action CarAppService, categoria
 * androidx.car.app.category.IOT e minCarApiLevel 6.
 */
public class HabixCarService extends CarAppService {

    @NonNull
    @Override
    public HostValidator createHostValidator() {
        // Prototipo installato a mano (niente Play Store): accetta
        // qualunque host Android Auto, come fanno le build di
        // sviluppo. Per una distribuzione vera va sostituito con
        // l'allowlist degli host firmati Google.
        return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR;
    }

    @NonNull
    @Override
    public Session onCreateSession() {
        return new Session() {
            @NonNull
            @Override
            public Screen onCreateScreen(@NonNull Intent intent) {
                return new HabixCarScreen(getCarContext());
            }
        };
    }
}
