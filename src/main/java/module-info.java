module vertx.rpc.services {
	requires transitive io.reactivex.rxjava3;
	requires transitive io.vertx.core;
	requires transitive vertx.rx.java3;
	requires com.fasterxml.jackson.databind;
	requires org.reactivestreams;
	requires static org.jetbrains.annotations;
	exports it.cavallium.vertx.rpcservice;
}
