package it.cavallium.vertx.rpcservice;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.MessageCodec;
import java.util.ArrayList;

record ServiceMethodRequest(Object[] arguments) {

	static class ServiceMethodRequestMessageCodec implements
		MessageCodec<ServiceMethodRequest, ServiceMethodRequest> {

		public static final ServiceMethodRequestMessageCodec INSTANCE
			= new ServiceMethodRequestMessageCodec();

		private ServiceMethodRequestMessageCodec() {
		}

		@Override
		public void encodeToWire(Buffer buffer, ServiceMethodRequest request) {
			if (request.arguments != null) {
				for (var argument : request.arguments) {
					ServiceUtils.writeJson(buffer, argument);
				}
			}
		}

		@Override
		public ServiceMethodRequest decodeFromWire(int pos, Buffer buffer) {
			// Stateless: Vert.x decodes lazily on each consumer's context, so one codec instance decodes concurrently
			var arguments = new ArrayList<>();
			while (pos < buffer.length()) {
				arguments.add(ServiceUtils.readJson(buffer, pos));
				pos = ServiceUtils.afterJson(buffer, pos);
			}
			return new ServiceMethodRequest(arguments.toArray());
		}

		@Override
		public ServiceMethodRequest transform(ServiceMethodRequest request) {
			return request;
		}

		@Override
		public String name() {
			return "ServiceMethodRequestCodec";
		}

		@Override
		public byte systemCodecID() {
			return -1;
		}
	}
}
