module vertx.rpc.services {
	requires io.reactivex.rxjava3;
	requires io.vertx.core;
	requires com.fasterxml.jackson.databind;
	requires org.jetbrains.annotations;
	requires org.reactivestreams;
	requires vertx.rx.java3;
	exports it.cavallium.vertx.rpcservice;
}
