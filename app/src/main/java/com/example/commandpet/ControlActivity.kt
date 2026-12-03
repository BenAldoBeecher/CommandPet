package com.example.commandpet

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class ControlActivity : AppCompatActivity() {

    private lateinit var tvEstadoConexion: TextView
    private lateinit var tvEstadoPlato: TextView
    private lateinit var tvDistancia: TextView
    private lateinit var tvDispensadoHoy: TextView
    private lateinit var btnConectar: Button
    private lateinit var btnMedir: Button
    private lateinit var btnDispensar: Button
    private lateinit var btnVolver: Button

    private lateinit var prefs: SharedPreferences
    private lateinit var dbHelper: DatabaseHelper

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bluetoothSocket: BluetoothSocket? = null
    private var outputStream: OutputStream? = null
    private var inputStream: InputStream? = null

    private var conectado = false
    @Volatile private var conectando = false
    @Volatile private var reconectando = false
    @Volatile private var desconexionManual = false
    @Volatile private var actividadActiva = true
    private var ultimoDispositivo: BluetoothDevice? = null
    private var ultimaDistancia = 0f
    private var ultimoEstado = "---"

    private val uuidSpp: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val claveCifrado = "CPET2026"
    private val maxReintentosReconexion = 5

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_control)

        tvEstadoConexion = findViewById(R.id.tvEstadoConexion)
        tvEstadoPlato = findViewById(R.id.tvEstadoPlato)
        tvDistancia = findViewById(R.id.tvDistancia)
        tvDispensadoHoy = findViewById(R.id.tvDispensadoHoy)
        btnConectar = findViewById(R.id.btnConectar)
        btnMedir = findViewById(R.id.btnMedir)
        btnDispensar = findViewById(R.id.btnDispensar)
        btnVolver = findViewById(R.id.btnVolver)

        prefs = getSharedPreferences("CommandPetPrefs", Context.MODE_PRIVATE)
        dbHelper = DatabaseHelper(this)

        bluetoothAdapter = BluetoothAdapter.getDefaultAdapter()

        actualizarContadorHoy()

        btnConectar.setOnClickListener {
            if (conectado || reconectando) {
                desconectar()
            } else if (!conectando) {
                verificarPermisosYConectar()
            }
        }

        btnMedir.setOnClickListener {
            enviarComando("MEDIR")
        }

        btnDispensar.setOnClickListener {
            enviarComando("D")
        }

        btnVolver.setOnClickListener {
            finish()
        }
    }

    private fun verificarPermisosYConectar() {
        if (bluetoothAdapter == null) {
            Toast.makeText(this, "El dispositivo no soporta Bluetooth", Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 101)
                return
            }
        }

        mostrarDispositivosVinculados()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            mostrarDispositivosVinculados()
        } else {
            Toast.makeText(this, "Permiso de Bluetooth denegado", Toast.LENGTH_SHORT).show()
        }
    }

    private fun mostrarDispositivosVinculados() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val dispositivos = bluetoothAdapter?.bondedDevices
        if (dispositivos.isNullOrEmpty()) {
            Toast.makeText(this, "No hay dispositivos Bluetooth vinculados", Toast.LENGTH_SHORT).show()
            return
        }

        val listaNombres = ArrayList<String>()
        val listaDispositivos = ArrayList<BluetoothDevice>()

        for (dispositivo in dispositivos) {
            listaNombres.add("${dispositivo.name}\n${dispositivo.address}")
            listaDispositivos.add(dispositivo)
        }

        val builder = AlertDialog.Builder(this)
        builder.setTitle("Seleccionar dispositivo")
        builder.setItems(listaNombres.toTypedArray()) { _, which ->
            conectar(listaDispositivos[which])
        }
        builder.show()
    }

    private fun conectar(dispositivo: BluetoothDevice) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        conectando = true
        desconexionManual = false
        ultimoDispositivo = dispositivo

        tvEstadoConexion.text = "Conectando..."
        tvEstadoConexion.setTextColor(Color.parseColor("#FB8C00"))

        Thread {
            try {
                conectarSocket(dispositivo)
                conectando = false
                if (desconexionManual || !actividadActiva) {
                    cerrarSocket()
                    conectado = false
                    return@Thread
                }

                runOnUiThread {
                    tvEstadoConexion.text = "Conectado a ${dispositivo.name}"
                    tvEstadoConexion.setTextColor(Color.parseColor("#2E7D32"))
                    btnConectar.text = "Desconectar"
                    btnMedir.isEnabled = true
                    btnDispensar.isEnabled = true
                    Toast.makeText(this, "Conexión exitosa", Toast.LENGTH_SHORT).show()
                }

                while (conectado && actividadActiva && !desconexionManual) {
                    recibirDatos()
                    if (!desconexionManual && actividadActiva && ultimoDispositivo != null) {
                        if (!intentarReconexion(ultimoDispositivo!!)) {
                            break
                        }
                    } else {
                        break
                    }
                }
            } catch (e: Exception) {
                conectando = false
                conectado = false
                cerrarSocket()
                if (!desconexionManual && actividadActiva) {
                    runOnUiThread {
                        actualizarUiDesconectado()
                        tvEstadoConexion.text = "Error al conectar"
                        tvEstadoConexion.setTextColor(Color.parseColor("#D32F2F"))
                        Toast.makeText(this, "No se pudo conectar al HC-05", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    private fun conectarSocket(dispositivo: BluetoothDevice) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("Permiso de Bluetooth no concedido")
        }

        val socket = dispositivo.createRfcommSocketToServiceRecord(uuidSpp)
        bluetoothSocket = socket
        socket.connect()
        outputStream = socket.outputStream
        inputStream = socket.inputStream
        conectado = true
    }

    private fun recibirDatos() {
        val stream = inputStream ?: return
        val reader = BufferedReader(InputStreamReader(stream, Charsets.US_ASCII))
        try {
            while (conectado && !desconexionManual && actividadActiva) {
                val linea = reader.readLine() ?: break
                runOnUiThread {
                    procesarLinea(linea.trim())
                }
            }
        } catch (_: Exception) {
        } finally {
            conectado = false
            cerrarSocket()
        }
    }

    private fun intentarReconexion(dispositivo: BluetoothDevice): Boolean {
        reconectando = true
        runOnUiThread {
            btnMedir.isEnabled = false
            btnDispensar.isEnabled = false
            btnConectar.text = "Desconectar"
            tvEstadoPlato.text = "---"
            tvEstadoPlato.setTextColor(Color.BLACK)
            tvDistancia.text = "Distancia: -- cm"
        }

        for (intento in 1..maxReintentosReconexion) {
            if (desconexionManual || !actividadActiva) {
                reconectando = false
                return false
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                reconectando = false
                return false
            }

            runOnUiThread {
                tvEstadoConexion.text = "Reconectando... ($intento/$maxReintentosReconexion)"
                tvEstadoConexion.setTextColor(Color.parseColor("#FB8C00"))
            }

            var pasos = 0
            while (pasos < 6 && !desconexionManual && actividadActiva) {
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
                pasos++
            }

            if (desconexionManual || !actividadActiva) {
                reconectando = false
                return false
            }

            try {
                conectarSocket(dispositivo)
                if (desconexionManual || !actividadActiva) {
                    cerrarSocket()
                    conectado = false
                    reconectando = false
                    return false
                }
                reconectando = false
                runOnUiThread {
                    tvEstadoConexion.text = "Conectado a ${dispositivo.name}"
                    tvEstadoConexion.setTextColor(Color.parseColor("#2E7D32"))
                    btnConectar.text = "Desconectar"
                    btnMedir.isEnabled = true
                    btnDispensar.isEnabled = true
                    Toast.makeText(this, "Reconexión exitosa", Toast.LENGTH_SHORT).show()
                }
                return true
            } catch (_: Exception) {
                cerrarSocket()
            }
        }

        reconectando = false
        if (!desconexionManual && actividadActiva) {
            runOnUiThread {
                actualizarUiDesconectado()
                Toast.makeText(this, "No se pudo reconectar al HC-05", Toast.LENGTH_SHORT).show()
            }
        }
        return false
    }

    private fun cifrarMensaje(texto: String): String {
        val clave = claveCifrado.toByteArray(Charsets.US_ASCII)
        val datos = texto.toByteArray(Charsets.US_ASCII)
        val sb = StringBuilder("#")
        var checksum = 0

        for (i in datos.indices) {
            val cifrado = (datos[i].toInt() xor clave[i % clave.size].toInt()) and 0xFF
            checksum = (checksum + cifrado) and 0xFF
            sb.append(String.format(Locale.US, "%02X", cifrado))
        }

        sb.append("*")
        sb.append(String.format(Locale.US, "%02X", checksum))
        return sb.toString()
    }

    private fun descifrarMensaje(trama: String): String? {
        if (!trama.startsWith("#")) return null
        val indiceAsterisco = trama.indexOf('*')
        if (indiceAsterisco <= 1 || indiceAsterisco + 3 != trama.length) return null

        val hexDatos = trama.substring(1, indiceAsterisco)
        val hexChecksum = trama.substring(indiceAsterisco + 1)
        if (hexDatos.length % 2 != 0) return null

        val checksumRecibido = hexAByte(hexChecksum, 0) ?: return null
        val clave = claveCifrado.toByteArray(Charsets.US_ASCII)
        val resultado = ByteArray(hexDatos.length / 2)
        var checksumCalculado = 0

        for (i in resultado.indices) {
            val byteCifrado = hexAByte(hexDatos, i * 2) ?: return null
            checksumCalculado = (checksumCalculado + byteCifrado) and 0xFF
            resultado[i] = (byteCifrado xor clave[i % clave.size].toInt()).toByte()
        }

        if (checksumCalculado != checksumRecibido) return null
        return String(resultado, Charsets.US_ASCII)
    }

    private fun hexAByte(hex: String, indice: Int): Int? {
        val n1 = Character.digit(hex[indice], 16)
        val n2 = Character.digit(hex[indice + 1], 16)
        if (n1 < 0 || n2 < 0) return null
        return (n1 shl 4) or n2
    }

    private fun procesarLinea(linea: String) {
        if (linea.isEmpty()) return
        val mensaje = descifrarMensaje(linea) ?: return

        val partes = mensaje.split(",")
        val comando = partes[0]

        when (comando) {
            "DATA" -> {
                if (partes.size >= 3) {
                    val distanciaStr = partes[1]
                    val estadoStr = partes[2]

                    ultimaDistancia = distanciaStr.toFloatOrNull() ?: 0f
                    ultimoEstado = estadoStr

                    tvDistancia.text = "Distancia: $distanciaStr cm"
                    tvEstadoPlato.text = estadoStr

                    if (estadoStr == "COMIDA") {
                        tvEstadoPlato.setTextColor(Color.parseColor("#2E7D32"))
                    } else {
                        tvEstadoPlato.setTextColor(Color.parseColor("#D32F2F"))
                    }
                }
            }
            "EVT" -> {
                if (partes.size >= 2) {
                    val evento = partes[1]
                    if (evento == "DISPENSADO_AUTO") {
                        incrementarContador()
                        dbHelper.insertarHistorial("AUTOMÁTICO", ultimaDistancia, ultimoEstado)
                        Toast.makeText(this, "¡Comida dispensada automáticamente!", Toast.LENGTH_SHORT).show()
                    } else if (evento == "DISPENSADO_MANUAL") {
                        incrementarContador()
                        dbHelper.insertarHistorial("MANUAL", ultimaDistancia, ultimoEstado)
                        Toast.makeText(this, "¡Comida dispensada manualmente!", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            "ERR" -> {
                tvDistancia.text = "Distancia: Sin eco"
            }
            "INFO" -> {
                Toast.makeText(this, "Comedero listo", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun enviarComando(comando: String) {
        if (!conectado || outputStream == null) {
            Toast.makeText(this, "No hay conexión con el comedero", Toast.LENGTH_SHORT).show()
            return
        }

        Thread {
            try {
                val trama = cifrarMensaje(comando) + "\n"
                outputStream?.write(trama.toByteArray(Charsets.US_ASCII))
                outputStream?.flush()
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Error al enviar comando", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    @Synchronized
    private fun cerrarSocket() {
        try {
            outputStream?.close()
        } catch (_: Exception) {
        }
        try {
            inputStream?.close()
        } catch (_: Exception) {
        }
        try {
            bluetoothSocket?.close()
        } catch (_: Exception) {
        }

        bluetoothSocket = null
        outputStream = null
        inputStream = null
    }

    private fun actualizarUiDesconectado() {
        tvEstadoConexion.text = "Desconectado"
        tvEstadoConexion.setTextColor(Color.parseColor("#D32F2F"))
        btnConectar.text = "Conectar Bluetooth"
        btnMedir.isEnabled = false
        btnDispensar.isEnabled = false
        tvEstadoPlato.text = "---"
        tvEstadoPlato.setTextColor(Color.BLACK)
        tvDistancia.text = "Distancia: -- cm"
    }

    private fun desconectar() {
        desconexionManual = true
        conectando = false
        conectado = false
        reconectando = false
        cerrarSocket()
        runOnUiThread {
            actualizarUiDesconectado()
        }
    }

    private fun actualizarContadorHoy() {
        val fechaHoy = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())
        val fechaGuardada = prefs.getString("fecha", "")

        if (fechaGuardada != fechaHoy) {
            prefs.edit()
                .putString("fecha", fechaHoy)
                .putInt("contador", 0)
                .apply()
        }

        val contador = prefs.getInt("contador", 0)
        tvDispensadoHoy.text = "Dispensado hoy: $contador veces"
    }

    private fun incrementarContador() {
        val contador = prefs.getInt("contador", 0) + 1
        prefs.edit().putInt("contador", contador).apply()
        tvDispensadoHoy.text = "Dispensado hoy: $contador veces"
    }

    override fun onDestroy() {
        super.onDestroy()
        actividadActiva = false
        desconectar()
        dbHelper.close()
    }
}
