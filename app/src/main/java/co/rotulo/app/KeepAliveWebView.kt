package co.rotulo.app

import android.content.Context
import android.view.View
import android.webkit.WebView

/**
 * WebView que sigue "visible" para el motor del navegador aunque la app pase a segundo plano o se apague la pantalla.
 * Sin esto, Chromium congela la página oculta: en el registro de Jaime una traducción "tardó" 844 s y la generación
 * se detuvo 11 minutos hasta que volvió a abrir la app. El trabajo pesado ya corre en el servicio en primer plano;
 * esto solo evita que la página que lo coordina se quede dormida.
 */
class KeepAliveWebView(context: Context) : WebView(context) {
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(View.VISIBLE)
    }
}
