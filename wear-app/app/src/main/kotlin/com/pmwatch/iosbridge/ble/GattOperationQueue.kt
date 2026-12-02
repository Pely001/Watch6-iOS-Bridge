package com.pmwatch.iosbridge.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.pmwatch.iosbridge.ancs.AncsConstants
import java.util.ArrayDeque
import java.util.UUID

/**
 * Serializes Android BLE GATT client operations on the main thread.
 *
 * Android's [BluetoothGatt] drops or rejects concurrent `writeDescriptor`, `writeCharacteristic`,
 * or `requestMtu` calls, and iOS ANCS disconnects or penalizes peers that overlap `Control Point`
 * requests while `Data Source` is still streaming multi-packet responses.
 */
@SuppressLint("MissingPermission")
class GattOperationQueue(
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onLog: (message: String, isError: Boolean) -> Unit,
) {
    sealed class Operation(val label: String) {
        data class RequestMtu(
            val mtu: Int,
            val onDone: ((Int, Int) -> Unit)? = null,
        ) : Operation("requestMtu($mtu)")

        data class EnableNotification(
            val serviceUuid: UUID,
            val characteristicUuid: UUID,
            val onResult: ((Int) -> Unit)? = null,
        ) : Operation("enableNotify($characteristicUuid)")

        data class WriteCharacteristic(
            val serviceUuid: UUID,
            val characteristicUuid: UUID,
            val payload: ByteArray,
            val onResult: ((Int) -> Unit)? = null,
        ) : Operation("writeChar($characteristicUuid, ${payload.size}B)") {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is WriteCharacteristic) return false
                return serviceUuid == other.serviceUuid &&
                    characteristicUuid == other.characteristicUuid &&
                    payload.contentEquals(other.payload)
            }

            override fun hashCode(): Int {
                var result = serviceUuid.hashCode()
                result = 31 * result + characteristicUuid.hashCode()
                result = 31 * result + payload.contentHashCode()
                return result
            }
        }

        /**
         * ANCS Control Point request that stays in-flight after GATT write confirmation until
         * [onControlPointResponseReceived] signals that the full Data Source frame has arrived
         * (or the soft timeout expires).
         */
        data class ControlPointTransaction(
            val serviceUuid: UUID,
            val characteristicUuid: UUID,
            val payload: ByteArray,
            val labelText: String,
            val onTimeout: (() -> Unit)? = null,
        ) : Operation(labelText) {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is ControlPointTransaction) return false
                return serviceUuid == other.serviceUuid &&
                    characteristicUuid == other.characteristicUuid &&
                    payload.contentEquals(other.payload) &&
                    labelText == other.labelText
            }

            override fun hashCode(): Int {
                var result = serviceUuid.hashCode()
                result = 31 * result + characteristicUuid.hashCode()
                result = 31 * result + payload.contentHashCode()
                result = 31 * result + labelText.hashCode()
                return result
            }
        }
    }

    private val queue = ArrayDeque<Operation>()
    private var inFlight: Operation? = null
    private var activeGatt: BluetoothGatt? = null

    private val timeoutRunnable = Runnable {
        val timedOut = inFlight ?: return@Runnable
        onLog("Timeout GATT em ${timedOut.label}", true)
        if (timedOut is Operation.ControlPointTransaction) {
            timedOut.onTimeout?.invoke()
        }
        finishCurrentAndDrain()
    }

    private val delayedDrainRunnable = Runnable {
        if (inFlight == null) {
            drainNext()
        }
    }

    fun attachGatt(gatt: BluetoothGatt?) {
        mainHandler.post {
            activeGatt = gatt
            if (gatt == null) {
                clearInternal()
            }
        }
    }

    fun enqueue(operation: Operation) {
        mainHandler.post {
            if (activeGatt == null) {
                onLog("Operação descartada (GATT desconectado): ${operation.label}", true)
                return@post
            }
            queue.addLast(operation)
            if (inFlight == null) {
                drainNext()
            }
        }
    }

    fun clear() {
        mainHandler.post { clearInternal() }
    }

    fun onMtuChanged(mtu: Int, status: Int) {
        mainHandler.post {
            val current = inFlight as? Operation.RequestMtu ?: return@post
            mainHandler.removeCallbacks(timeoutRunnable)
            current.onDone?.invoke(mtu, status)
            finishCurrentAndDrain()
        }
    }

    fun onDescriptorWrite(descriptorUuid: UUID, status: Int) {
        mainHandler.post {
            val current = inFlight as? Operation.EnableNotification ?: return@post
            if (descriptorUuid == AncsConstants.CCCD_UUID) {
                mainHandler.removeCallbacks(timeoutRunnable)
                current.onResult?.invoke(status)
                finishCurrentAndDrain()
            }
        }
    }

    fun onCharacteristicWrite(characteristicUuid: UUID, status: Int) {
        mainHandler.post {
            when (val current = inFlight) {
                is Operation.WriteCharacteristic -> {
                    if (current.characteristicUuid == characteristicUuid) {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        current.onResult?.invoke(status)
                        finishCurrentAndDrain()
                    }
                }

                is Operation.ControlPointTransaction -> {
                    if (current.characteristicUuid == characteristicUuid && status != BluetoothGatt.GATT_SUCCESS) {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        current.onTimeout?.invoke()
                        finishCurrentAndDrain()
                    }
                    // If GATT_SUCCESS, keep inFlight until Data Source completes or soft timeout fires
                }

                else -> Unit
            }
        }
    }

    /**
     * Releases an active [Operation.ControlPointTransaction] once Data Source finishes streaming,
     * pausing briefly before dispatching the next queued Control Point request.
     */
    fun onControlPointResponseReceived() {
        mainHandler.post {
            if (inFlight is Operation.ControlPointTransaction) {
                mainHandler.removeCallbacks(timeoutRunnable)
                inFlight = null
                mainHandler.removeCallbacks(delayedDrainRunnable)
                mainHandler.postDelayed(delayedDrainRunnable, INTER_COMMAND_DELAY_MS)
            }
        }
    }

    private fun clearInternal() {
        mainHandler.removeCallbacks(timeoutRunnable)
        mainHandler.removeCallbacks(delayedDrainRunnable)
        queue.clear()
        inFlight = null
    }

    private fun finishCurrentAndDrain() {
        inFlight = null
        drainNext()
    }

    private fun drainNext() {
        if (inFlight != null) return
        val gatt = activeGatt ?: return
        val next = queue.pollFirst() ?: return

        inFlight = next
        val timeoutMs = if (next is Operation.ControlPointTransaction) {
            CONTROL_POINT_RESPONSE_TIMEOUT_MS
        } else {
            OPERATION_TIMEOUT_MS
        }
        mainHandler.postDelayed(timeoutRunnable, timeoutMs)

        val dispatched = when (next) {
            is Operation.RequestMtu -> {
                gatt.requestMtu(next.mtu)
            }

            is Operation.EnableNotification -> {
                executeEnableNotification(gatt, next)
            }

            is Operation.WriteCharacteristic -> {
                executeWriteCharacteristic(gatt, next.serviceUuid, next.characteristicUuid, next.payload)
            }

            is Operation.ControlPointTransaction -> {
                executeWriteCharacteristic(gatt, next.serviceUuid, next.characteristicUuid, next.payload)
            }
        }

        if (!dispatched) {
            mainHandler.removeCallbacks(timeoutRunnable)
            onLog("Falha ao iniciar ${next.label}", true)
            when (next) {
                is Operation.EnableNotification -> next.onResult?.invoke(BluetoothGatt.GATT_FAILURE)
                is Operation.WriteCharacteristic -> next.onResult?.invoke(BluetoothGatt.GATT_FAILURE)
                is Operation.ControlPointTransaction -> next.onTimeout?.invoke()
                is Operation.RequestMtu -> next.onDone?.invoke(23, BluetoothGatt.GATT_FAILURE)
            }
            finishCurrentAndDrain()
        }
    }

    private fun executeEnableNotification(
        gatt: BluetoothGatt,
        op: Operation.EnableNotification,
    ): Boolean {
        val service = gatt.getService(op.serviceUuid) ?: return false
        val characteristic = service.getCharacteristic(op.characteristicUuid) ?: return false
        if (!gatt.setCharacteristicNotification(characteristic, true)) return false

        val cccd = characteristic.getDescriptor(AncsConstants.CCCD_UUID) ?: return false
        return writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
    }

    private fun executeWriteCharacteristic(
        gatt: BluetoothGatt,
        serviceUuid: UUID,
        characteristicUuid: UUID,
        payload: ByteArray,
    ): Boolean {
        val service = gatt.getService(serviceUuid) ?: return false
        val characteristic = service.getCharacteristic(characteristicUuid) ?: return false
        return writeCharacteristicCompat(gatt, characteristic, payload)
    }

    @Suppress("DEPRECATION")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            descriptor.value = value
            gatt.writeDescriptor(descriptor)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray,
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                payload,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            characteristic.value = payload
            gatt.writeCharacteristic(characteristic)
        }
    }

    companion object {
        private const val OPERATION_TIMEOUT_MS = 3000L
        private const val CONTROL_POINT_RESPONSE_TIMEOUT_MS = 1800L
        private const val INTER_COMMAND_DELAY_MS = 25L
    }
}
