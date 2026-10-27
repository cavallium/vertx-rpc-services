package it.cavallium.vertx.rpcservice;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.MessageCodec;

record ServiceMethodReturnValue<T>(T value) {

	@SuppressWarnings("rawtypes")
	static class ServiceMethodReturnValueMessageCodec implements
		MessageCodec<ServiceMethodReturnValue, ServiceMethodReturnValue> {

		public static final ServiceMethodReturnValueMessageCodec INSTANCE
			= new ServiceMethodReturnValueMessageCodec();

		private ServiceMethodReturnValueMessageCodec() {
		}

		@Override
		public void encodeToWire(Buffer buffer, ServiceMethodReturnValue request) {
			ServiceUtils.writeJson(buffer, request.value);
		}

		@Override
		public ServiceMethodReturnValue<?> decodeFromWire(int pos, Buffer buffer) {
			return new ServiceMethodReturnValue<>(ServiceUtils.readJson(buffer, pos));
		}

		@Override
		public ServiceMethodReturnValue<?> transform(ServiceMethodReturnValue request) {
			return request;
		}

		@Override
		public String name() {
			return "ServiceMethodReturnValueCodec";
		}

		@Override
		public byte systemCodecID() {
			return -1;
		}
	}
}
