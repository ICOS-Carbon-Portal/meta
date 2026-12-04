'use strict';

import ajax from '../common/ajax.js';

export default {
	listClasses(){
		return ajax.getJson('getExposedClasses');
	},

	listIndividuals(classUri){
		var url = 'listIndividuals?classUri=' + encodeURIComponent(classUri);
		return ajax.getJson(url);
	},

	getIndividualsSparql(classUri){
		var url = 'getIndividualsSparql?classUri=' + encodeURIComponent(classUri);
		return ajax.getJson(url).then(function(response){
			return response.query;
		});
	},

	getIndividual(uri){
		var url = 'getIndividual?uri=' + encodeURIComponent(uri);
		return ajax.getJson(url);
	},

	checkUri(uri){
		var url = 'checkIfUriIsFree?uri=' + encodeURIComponent(uri);

		return ajax.getJson(url).then(function(isAvailable){
			return {candidateUri: uri, uriAvailable: isAvailable};
		});
	},

	createIndividual(uri, rdfType){
		var url = ['createIndividual?uri=', encodeURIComponent(uri), '&typeUri=', encodeURIComponent(rdfType)].join('');
		return ajax.postJsonAndRead(url, {}); //dummy payload, resolves with the created URI
	},

	deleteIndividual(uri){
		var url = 'deleteIndividual?uri=' + encodeURIComponent(uri);
		return ajax.postJson(url, {}); //dummy payload
	},

	applyUpdates(updates){
		return ajax.postJson('applyupdates', updates);
	},

	performReplacement(replacement){
		return ajax.postJson('performreplacement', replacement);
	},

	getRangeValues(individClassUri, propUri){
		var url = ['getRangeValues?classUri=', encodeURIComponent(individClassUri), '&propUri=', encodeURIComponent(propUri)].join('');
		return ajax.getJson(url);
	}
};
